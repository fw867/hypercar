package io.github.hypercar.net

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.net.Inet6Address
import java.net.InetAddress

/** Query-local cache; a malformed datagram never publishes partial records. No DNS lookups. */
internal class AirplayDnsRecords(
    private val preserveDirectIpv4: Boolean = false,
    private val verifyByFamily: Boolean = false,
    private val now: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    data class Endpoint(val host: String, val port: Int, val instance: String, val model: String?, val targetHost: String = "",
        val addresses: List<String> = listOf(host), val directResponder: String? = null, val dualStackAddresses: List<String> = emptyList(),
        val srvResponder: String? = null, val proofExpiresAtMs: Long = Long.MAX_VALUE)
    data class Question(val labels: List<String>, val type: Int) {
        constructor(name: String, type: Int) : this(name.trimEnd('.').split('.'), type)
    }
    private data class Record(
        val owner: List<String>, val type: Int, val value: String, val target: List<String>?,
        val expires: Long, val flush: Boolean, val received: Long, val goodbye: Boolean, val peer: String?,
        val priorFamily: Record? = null,
    ) {
        fun observation(time: Long, ipv6: Boolean): Record? =
            if (peer?.contains(':') == ipv6) this
            else priorFamily?.takeIf { it.expires > time && it.peer?.contains(':') == ipv6 }

        fun directSource(time: Long, ipv6: Boolean): String? = observation(time, ipv6)?.peer

        fun matches(other: Record): Boolean =
            owner == other.owner && type == other.type && value == other.value && target == other.target
    }
    private val cache = mutableListOf<Record>()
    private val browsedInstances = mutableSetOf<List<String>>()
    // H3 collects both families, preferring a directly verified IPv4 hotspot.
    // An older SRV still inside the cache-flush grace period must not resurface
    // when its replacement expires or is withdrawn.
    private val strictHotspot = preserveDirectIpv4 && verifyByFamily
    private val latestSrv = mutableMapOf<List<String>, Record>()

    fun accept(data: ByteArray, length: Int, scopeId: Int = 0, peer: String? = null) {
        if (length !in 12..data.size) return
        val bytes = data.copyOf(length)
        fun u16(i: Int): Int {
            require(i >= 0 && i + 2 <= length)
            return ((bytes[i].toInt() and 255) shl 8) or (bytes[i + 1].toInt() and 255)
        }
        fun name(start: Int): Pair<List<String>, Int> {
            var cursor = start; var end = -1; var hops = 0; var total = 0
            val labels = mutableListOf<String>()
            while (true) {
                require(cursor in 0 until length && hops++ < 128)
                val size = bytes[cursor].toInt() and 255
                when {
                    size == 0 -> return labels to if (end >= 0) end else cursor + 1
                    size and 0xc0 == 0xc0 -> {
                        val pointer = u16(cursor) and 0x3fff
                        if (end < 0) end = cursor + 2
                        cursor = pointer
                    }
                    else -> {
                        require(size <= 63 && cursor + size + 1 <= length)
                        total += size + 1; require(total <= 254)
                        // DNS folds ASCII case. Literal punctuation and UTF-8
                        // characters inside an instance label must survive resolve.
                        val label = String(bytes, cursor + 1, size, Charsets.UTF_8)
                        labels += buildString(label.length) {
                            label.forEach { append(if (it in 'A'..'Z') it.lowercaseChar() else it) }
                        }
                        cursor += size + 1
                    }
                }
            }
        }
        val decoded = mutableListOf<Record>()
        runCatching {
            require(u16(2) and 0x800f == 0x8000)
            if (verifyByFamily) require(u16(2) and 0x7a00 == 0) // standard, untruncated response
            var pos = 12
            repeat(u16(4)) { val (_, end) = name(pos); pos = end + 4; require(pos <= length) }
            val count = u16(6) + u16(8) + u16(10)
            require(count <= length / 11)
            repeat(count) {
                val (owner, end) = name(pos); pos = end
                val type = u16(pos); val rawClass = u16(pos + 2)
                val ttl = (u16(pos + 4).toLong() shl 16) or u16(pos + 6).toLong()
                val size = u16(pos + 8); val start = pos + 10; pos = start + size
                require(pos <= length)
                if (rawClass and 0x7fff != 1) return@repeat
                val isInstance = owner.size == SERVICE_LABELS.size + 1 && owner.drop(1) == SERVICE_LABELS
                var target: List<String>? = null
                val value = when (type) {
                    12 -> if (owner == SERVICE_LABELS) {
                        val (instance, nameEnd) = name(start)
                        require(if (verifyByFamily) nameEnd == pos else nameEnd <= pos)
                        target = instance
                        ""
                    } else null
                    33 -> if (isInstance) {
                        require(size >= 7)
                        val port = u16(start + 4); require(port in 1..65535)
                        val (host, nameEnd) = name(start + 6)
                        require(if (verifyByFamily) nameEnd == pos && host.isNotEmpty() else nameEnd <= pos)
                        target = host
                        port.toString()
                    } else null
                    1, 28 -> {
                        require(size == if (type == 1) 4 else 16)
                        val raw = bytes.copyOfRange(start, pos)
                        val ip = InetAddress.getByAddress(raw)
                        if (ip is Inet6Address && ip.isLinkLocalAddress && scopeId > 0)
                            Inet6Address.getByAddress(null, raw, scopeId).hostAddress else ip.hostAddress
                    }
                    16 -> if (isInstance) {
                        var i = start; var model = ""
                        while (i < pos) {
                            val n = bytes[i++].toInt() and 255; require(i + n <= pos)
                            val text = String(bytes, i, n, Charsets.UTF_8); i += n
                            if (text.startsWith("model=", true)) model = text.substringAfter('=')
                        }
                        model
                    } else null
                    else -> null
                }
                if (value != null) {
                    val received = now()
                    decoded += Record(owner, type, value, target, received + ttl * 1000, rawClass and 0x8000 != 0, received, ttl == 0L, peer)
                }
            }
        }.onSuccess {
            val time = now()
            prune(time)
            // RFC 6762 10.2: preserve recently received siblings across packets/interfaces;
            // older flushed records expire after one second, allowing a peer to rescue them.
            val flushSets = decoded.filter { it.type != 12 && it.flush && !it.goodbye }
                .map { it.owner to it.type }.toSet()
            for (i in cache.indices) {
                val old = cache[i]
                if ((old.owner to old.type) in flushSets && time - old.received >= 1000) {
                    // A replacement in this RRset retires both observations. An exact
                    // refresh changes only the announcing family's lifetime.
                    if (verifyByFamily && decoded.any { !it.goodbye && it.matches(old) }) continue
                    cache[i] = old.copy(expires = minOf(old.expires, time + 1000),
                        priorFamily = if (verifyByFamily) null else old.priorFamily)
                }
            }
            decoded.forEach { record ->
                if (record.type == 12) browsedInstances += requireNotNull(record.target)
                if (record.goodbye) {
                    // Keep this exact record available for a rescue announcement.
                    var matched = false
                    for (i in cache.indices) {
                        val old = cache[i]
                        if (old.matches(record)) {
                            matched = true
                            cache[i] = old.copy(
                                expires = minOf(old.expires, time + 1000),
                                received = if (old.type == 12 && !old.goodbye) time else old.received,
                                goodbye = true,
                            )
                        }
                    }
                    if (!matched && record.type == 12) cache += record.copy(expires = time + 1000)
                } else {
                    if (strictHotspot && record.type == 33) latestSrv[record.owner] = record
                    // A duplicate on the other family cannot extend the original sender's TTL.
                    // Retain at most one opposite-family observation, never a chain.
                    val ipv6 = record.peer?.contains(':')
                    val prior = if (ipv6 != null && (verifyByFamily || preserveDirectIpv4 && ipv6)) {
                        cache.firstOrNull { it.matches(record) && !it.goodbye }?.let { old ->
                            if (old.peer?.contains(':') == !ipv6) old.copy(priorFamily = null)
                            else old.priorFamily?.takeIf { it.expires > time }
                        }
                    } else null
                    cache.removeAll { it.matches(record) }
                    cache += if (prior != null) record.copy(priorFamily = prior) else record
                }
            }
        }
    }

    private fun prune(time: Long = now()) {
        // A shorter duplicate must not withdraw a still-live observation on the other family.
        if (verifyByFamily) for (i in cache.indices) {
            val record = cache[i]
            val prior = record.priorFamily ?: continue
            if (!record.goodbye && record.expires <= time && prior.expires > time) cache[i] = prior
        }
        val expiredInstances = cache.filter { it.type == 12 && it.expires <= time }
            .associate { requireNotNull(it.target) to if (it.goodbye) it.received else it.expires }
        // SRV/TXT from the old listing must not be reused for a new PTR.
        // Keep fresher split replies and shared host address records.
        cache.removeAll { record ->
            record.expires <= time || ((record.type == 33 || record.type == 16) &&
                expiredInstances[record.owner]?.let { record.received <= it } == true)
        }
    }

    fun pendingQuestions(): List<Question> {
        prune()
        val questions = linkedSetOf(Question(SERVICE_LABELS, 12))
        val instances = cache.filter { it.type == 12 }.mapNotNull { it.target } +
            cache.filter { it.type == 33 }.map { it.owner }
        instances.distinct().forEach { instance ->
            if (cache.none { it.owner == instance && it.type == 33 }) questions += Question(instance, 33)
            if (cache.none { it.owner == instance && it.type == 16 }) questions += Question(instance, 16)
        }
        cache.filter { it.type == 33 }.groupBy { it.owner }.values.map { it.last() }.forEach { service ->
            val host = requireNotNull(service.target)
            // Query both even when one family already resolved; the peer may have several addresses.
            if (cache.none { it.owner == host && it.type == 1 }) questions += Question(host, 1)
            if (cache.none { it.owner == host && it.type == 28 }) questions += Question(host, 28)
        }
        return questions.toList()
    }

    fun first(accept: (Endpoint) -> Boolean = { true }): Endpoint? {
        val time = now()
        prune(time)
        val listed = cache.filter { it.type == 12 && !it.goodbye }.mapNotNull { it.target }.toSet()
        cache.filter { it.type == 33 && (!verifyByFamily || !it.goodbye) && (it.owner !in browsedInstances || it.owner in listed) }
            .groupBy { it.owner }.values.map { it.last() }.forEach { service ->
            if (strictHotspot && latestSrv[service.owner]?.matches(service) != true) return@forEach
            val port = service.value.toInt()
            val host = requireNotNull(service.target)
            val model = cache.lastOrNull { it.owner == service.owner && it.type == 16 }?.value?.ifEmpty { null }
            val records = cache.filter { it.owner == host && (it.type == 1 || it.type == 28) &&
                (!verifyByFamily || !it.goodbye) }
            val candidates = records.map { it.value }.distinct()
            // Ordinary discovery can combine responders. Cross-family handoff needs a live,
            // unambiguous PTR/SRV and both address records from the advertised receiver itself.
            val peer = service.peer
            val uniqueService = cache.none { it.type == 33 && it.owner == service.owner && it !== service && !it.goodbye }
            // Interleaved PTR/A/AAAA packets can replace the latest sender of
            // an identical record. Use that sender's own unexpired observation.
            fun fromPeer(record: Record): Record? = if (strictHotspot && peer != null)
                record.observation(time, ':' in peer)?.takeIf { it.peer == peer }
            else record.takeIf { it.peer == peer }
            val listing = cache.firstOrNull { it.type == 12 && it.target == service.owner && !it.goodbye }
            val dualStack = if (peer != null && !service.goodbye && uniqueService && listing?.let(::fromPeer) != null) {
                records.filter { !it.goodbye && fromPeer(it) != null }.map { it.value }.takeIf { addresses ->
                    addresses.any { ':' in it } && addresses.count { ':' !in it } == 1 &&
                        addresses.any { EndpointScope.sameAddressOnNetwork(it, peer) }
                }.orEmpty()
            } else emptyList()
            // A sender must prove the entire live PTR → SRV → A/AAAA chain on its own family.
            fun directAddress(ipv6: Boolean): Record? {
                if (service.goodbye || (!uniqueService && (preserveDirectIpv4 || verifyByFamily))) return null
                val sender = service.directSource(time, ipv6) ?: return null
                if (cache.none {
                    it.type == 12 && !it.goodbye && it.target == service.owner && it.directSource(time, ipv6) == sender
                }) return null
                return records.firstOrNull {
                    !it.goodbye && it.type == (if (ipv6) 28 else 1) && it.directSource(time, ipv6) == sender &&
                        if (ipv6) EndpointScope.sameAddressOnNetwork(it.value, sender) &&
                            it.value.substringAfter('%', "") == sender.substringAfter('%', "")
                        else it.value == sender
                }
            }
            val directV4 = directAddress(false)
            val directV6 = if (verifyByFamily) directAddress(true) else null
            fun proofExpiry(address: Record): Long {
                val ipv6 = address.type == 28
                val ptr = checkNotNull(listing)
                var until = minOf(checkNotNull(ptr.observation(time, ipv6)).expires,
                    checkNotNull(service.observation(time, ipv6)).expires,
                    checkNotNull(address.observation(time, ipv6)).expires)
                if (dualStack.isNotEmpty()) {
                    until = minOf(until, service.expires, checkNotNull(fromPeer(ptr)).expires)
                    for (rr in records) if (rr.value in dualStack) {
                        fromPeer(rr)?.let { until = minOf(until, it.expires) }
                    }
                }
                return until
            }
            // A box can list its gateway before its own A record.
            val ordered = if (preserveDirectIpv4 && directV4 != null && records.first() !== directV4)
                listOf(directV4) + records.filterNot { it === directV4 } else records
            ordered.forEach { address ->
                val direct = address.value.takeIf { address === directV4 || address === directV6 }
                val endpoint = Endpoint(address.value, port, service.owner.joinToString("."), model, host.joinToString("."),
                    listOf(address.value) + candidates.filter { it != address.value }, direct, dualStack,
                    peer.takeIf { preserveDirectIpv4 || verifyByFamily },
                    if (strictHotspot && direct != null) proofExpiry(address) else Long.MAX_VALUE)
                if (accept(endpoint)) return endpoint
            }
        }
        return null
    }

    companion object {
        const val SERVICE = "_airplay._tcp.local"
        private val SERVICE_LABELS = SERVICE.split('.')
        fun query(questions: List<Question>): ByteArray = ByteArrayOutputStream().apply {
            val out = DataOutputStream(this)
            out.writeShort(0); out.writeShort(0); out.writeShort(questions.size)
            out.writeShort(0); out.writeShort(0); out.writeShort(0)
            questions.forEach { question ->
                question.labels.forEach { label ->
                    val bytes = label.toByteArray(Charsets.UTF_8); require(bytes.size in 1..63)
                    out.writeByte(bytes.size); out.write(bytes)
                }
                out.writeByte(0); out.writeShort(question.type); out.writeShort(1)
            }
        }.toByteArray()
    }
}
