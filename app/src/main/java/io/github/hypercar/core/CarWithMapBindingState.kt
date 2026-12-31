package io.github.hypercar.core

import io.github.hypercar.carui.MapProvider
import io.github.hypercar.session.CarWithSourceProvider
import io.github.hypercar.session.StartupRequirements
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.StampedLock

/** Identity supplied by DisplayManager, never inferred from a numeric display ID alone. */
internal data class CarWithMapIdentity(
    val id: Int, val uniqueId: String, val name: String, val ownerUid: Int,
    val ownerPackage: String, val type: Int, val width: Int, val height: Int,
    val windowToken: String? = null,
    val carPlusHostToken: String? = null,
    val surfaceKey: String? = null,
    val amapWindowToken: String? = null,
    val carPlusDpi: Int? = null,
    val layerPackage: String? = null,
    // Present only on a verified Car+ card. The host is a bare display, never the capture target.
    val carPlusSplitHost: CarWithMapIdentity? = null,
    val carPlusMapLayer: String? = null,
    val carPlusHostLayer: String? = null,
) {
    val xiaomiParent get() = ownerPackage == CarWithSourceProvider.Xiaomi.packageName && name == ownerPackage
    // Preserve the Baidu tag for its HUD and the original UCar wire format.
    val xiaomiBaidu get() = ownerPackage == CarWithSourceProvider.Xiaomi.packageName && windowToken != null && layerPackage == null
    val contentWindow get() = xiaomiBaidu || layerPackage != null
    val systemMapWindow get() = windowToken != null && ownerPackage in StartupRequirements.SYSTEM_MAP_PACKAGES
    // HiCarMapsActivity can move onto the mini-map host. Use its actual
    // window density, never the handset's density or a previous binding's.
    val baiduMapDpi: Int? get() {
        if (!xiaomiBaidu || !verifiedXiaomiHost()) return null
        val key = surfaceKey ?: return null
        if (!key.startsWith("c.") || !surface.matches(key)) return null
        return key.substringAfter('.').substringAfter('.').substringBefore('.').toIntOrNull()
            ?.takeIf { it in 72..960 }
    }
    val xiaomiAmap get() = id > 0 && type == 5 && ownerPackage == CarWithSourceProvider.Xiaomi.packageName && windowToken == null
    // The bare display is also used during discovery. Only the visible phone
    // AMap activity has both the window token and a verified layer identity.
    val boundXiaomiAmap get() = xiaomiAmap && layerPackage == null && amapWindowToken != null && surfaceKey != null
    val boundXiaomiWindow get() = ownerPackage == CarWithSourceProvider.Xiaomi.packageName &&
        (contentWindow || amapWindowToken != null)
    val mapProvider get() = when {
        layerPackage != null -> MapProvider.entries.firstOrNull { it.packageName == layerPackage }
        xiaomiBaidu -> MapProvider.BAIDU
        else -> MapProvider.AMAP
    }
    val dedicatedMiniMap get() = !xiaomiParent && verifiedXiaomiHost()
    fun acceptsLayer(pkg: String): Boolean {
        if (pkg.length > 255 || !packageId.matches(pkg) || pkg == ownerPackage) return false
        if (ownerPackage == CarWithSourceProvider.Xiaomi.packageName) {
            if (!verifiedXiaomiHost() || pkg == MapProvider.BAIDU.packageName || pkg == MapProvider.AMAP.packageName) return false
            if (!xiaomiParent) return true
        } else if (ownerPackage !in StartupRequirements.SYSTEM_MAP_PACKAGES) return false
        return MapProvider.entries.any { it.packageName == pkg }
    }
    fun verifiedXiaomiHost(): Boolean {
        if (ownerPackage != CarWithSourceProvider.Xiaomi.packageName || ownerUid < 10000 ||
            id <= 0 || type != 5 || (!xiaomiParent && name != "com.xiaomi.ucar.minimap")) return false
        val prefix = "virtual:$ownerPackage,$ownerUid,$name,"
        return uniqueId.startsWith(prefix) && uniqueId.length > prefix.length &&
            uniqueId.substring(prefix.length).all { it in '0'..'9' }
    }
    val carPlusOwner get() = isCarPlusOwner(ownerPackage, ownerUid)
    val boundCarPlusMap get() = id > 0 && type == 5 && windowToken != null && carPlusOwner &&
        (ownerPackage.isNotEmpty() || carPlusHostToken != null)
    // Car+ supplies the visible UCar activity token (and a separate Car+ host
    // token on anonymous displays), never Xiaomi's tagged surface identity.
    val boundCarPlusAmap get() = boundCarPlusMap && layerPackage == null &&
        amapWindowToken == null && surfaceKey == null
    val boundLinkAmap get() = boundCarPlusAmap || boundXiaomiAmap
    val fastAmapCapture get() = xiaomiAmap || boundCarPlusMap
    val requiresWindowProof get() = systemMapWindow || boundXiaomiWindow || boundCarPlusMap
    fun displayOnly() = copy(windowToken = null, carPlusHostToken = null, surfaceKey = null, amapWindowToken = null,
        layerPackage = null, carPlusSplitHost = null, carPlusMapLayer = null, carPlusHostLayer = null)
    // Surface recreation invalidates pixels, but does not by itself change the Link route.
    fun sameSplitWindows(other: CarWithMapIdentity) = carPlusSplitHost != null &&
        copy(carPlusMapLayer = other.carPlusMapLayer, carPlusHostLayer = other.carPlusHostLayer) == other
    fun wire(): Array<String> {
        val host = carPlusSplitHost
        if (host != null) {
            require(boundCarPlusAmap && host.carPlusSplitHost == null)
            return CarPlusHudPair(displayOnly(), host, requireNotNull(windowToken), requireNotNull(carPlusHostToken))
                .wire().also { it[0] = CarPlusHudPair.VIDEO_TAG } +
                arrayOf(carPlusMapLayer.orEmpty(), carPlusHostLayer.orEmpty())
        }
        return arrayOf(id.toString(), uniqueId, name, ownerUid.toString(), ownerPackage,
            type.toString(), width.toString(), height.toString()).let { fields ->
            val window = if (boundCarPlusMap && carPlusDpi != null) "carplus:$carPlusDpi:$windowToken" else windowToken
            when {
                amapWindowToken != null -> fields + (AMAP_WINDOW + amapWindowToken + (surfaceKey?.let { ":$it" } ?: ""))
                layerPackage != null -> fields + (MAP_WINDOW + layerPackage + ":" + windowToken + ":" + requireNotNull(surfaceKey))
                xiaomiBaidu -> fields + (BAIDU_WINDOW + windowToken + ":" + requireNotNull(surfaceKey))
                carPlusHostToken != null -> fields + arrayOf(requireNotNull(window), carPlusHostToken)
                window != null -> fields + window
                else -> fields
            }
        }
    }
    companion object {
        const val BAIDU_WINDOW = "baidu:"
        const val AMAP_WINDOW = "amap:"
        const val MAP_WINDOW = "map:"
        private val packageId = Regex("""[A-Za-z][\w]*(?:\.[\w]+)+""")
        private val surface = Regex("""[mc]\.\d{5,10}\.\d{1,5}\.\d{1,20}\.[0-9a-fA-F]{1,16}""")
        private val token = Regex("[0-9a-fA-F]{1,16}")
        // ColorOS can omit the package on a system virtual display. Preserve that
        // distinction from "android" when comparing identities across captures.
        private fun isCarPlusOwner(pkg: String, uid: Int) = (pkg.isEmpty() && uid == 1000) ||
            pkg == "android" || pkg == "com.autonavi.minimap" ||
            pkg.startsWith("com.oplus.") || pkg.startsWith("com.coloros.")

        fun parse(fields: Array<String>?, discoveringCarPlus: Boolean = false): CarWithMapIdentity? {
            if (fields == null) return null
            if (!discoveringCarPlus && fields.firstOrNull() == CarPlusHudPair.VIDEO_TAG)
                return CarPlusHudPair.parseVideo(fields)
            if (fields.size !in 8..10) return null
            val tagged = fields.getOrNull(8)
            val layer = tagged?.takeIf { it.startsWith(MAP_WINDOW) }?.removePrefix(MAP_WINDOW)?.split(':', limit = 3)
            if (layer != null && (fields.size != 9 || layer.size != 3 || !surface.matches(layer[2]))) return null
            val baiduParts = tagged?.takeIf { it.startsWith(BAIDU_WINDOW) }
                ?.removePrefix(BAIDU_WINDOW)?.split(':', limit = 2)
            if (baiduParts != null && (baiduParts.size != 2 || !surface.matches(baiduParts[1]))) return null
            val baidu = baiduParts != null
            val amapTag = tagged?.takeIf { it.startsWith(AMAP_WINDOW) }?.removePrefix(AMAP_WINDOW)
            val amap = amapTag?.substringBefore(':')
            val amapKey = amapTag?.takeIf { ':' in it }?.substringAfter(':')
            if (amapKey != null && (!amapKey.startsWith("c.") || !surface.matches(amapKey))) return null
            if (amap != null && (fields.size != 9 || fields[4] != CarWithSourceProvider.Xiaomi.packageName ||
                    !token.matches(amap))) return null
            // Keep the original host field and support older shell services without density.
            val plus = tagged?.takeIf { it.startsWith("carplus:") }?.split(':', limit = 3)
            val dpi = plus?.let {
                if (it.size != 3) return null
                it[1].toIntOrNull()?.takeIf { n -> n in 72..960 } ?: return null
            }
            val window = layer?.get(1) ?: plus?.last() ?: baiduParts?.first() ?: tagged?.takeIf { amap == null }
            val surfaceKey = layer?.last() ?: baiduParts?.last() ?: amapKey
            // Anonymous displays have no package binding. Carry both verified
            // window identities through Binder, even if UCar survives a host switch.
            val host = fields.getOrNull(9)
            if ((fields[4].isEmpty() && window != null) != (host != null)) return null
            if (host != null && (!token.matches(host) || host == window)) return null
            val uid = fields[3].toIntOrNull() ?: return null
            // A delegated Car+ display is only a candidate until the shell binds a visible UCar window.
            val carPlus = isCarPlusOwner(fields[4], uid) && (discoveringCarPlus || window != null)
            if (dpi != null && !carPlus) return null
            if (window != null) {
                if (!token.matches(window)) return null
                if (layer == null && !baidu && !carPlus && fields[4] !in StartupRequirements.SYSTEM_MAP_PACKAGES) return null
            }
            val id = fields[0].toIntOrNull() ?: return null
            val type = fields[5].toIntOrNull() ?: return null
            val w = fields[6].toIntOrNull() ?: return null
            val h = fields[7].toIntOrNull() ?: return null
            // Car+ and system CarLife+ display names vary. The shell also verifies the unique
            // owner UID and visible window before and after each filtered read.
            val validName = when (fields[4]) {
                CarWithSourceProvider.Xiaomi.packageName -> fields[2] == "com.xiaomi.ucar.minimap" || fields[2] == fields[4]
                CarWithSourceProvider.Oppo.packageName, in StartupRequirements.SYSTEM_MAP_PACKAGES -> fields[2].isNotBlank()
                else -> carPlus && fields[2].isNotBlank()
            }
            if (id <= 0 || fields[1].isBlank() || !validName || uid < 0 ||
                uid < 10000 && !(carPlus && uid == 1000) || type != 5 ||
                w !in 1..16384 || h !in 1..16384) return null
            return CarWithMapIdentity(id, fields[1], fields[2], uid, fields[4], type, w, h, window, host, surfaceKey, amap, dpi, layer?.first())
                .takeIf { layer == null || it.acceptsLayer(layer.first()) }
                ?.takeIf { !baidu || it.verifiedXiaomiHost() }
        }
    }
}

// Both proofs identify the same two displays. The original HUD tag cannot be
// parsed as video. Only the shell's stricter live check can issue a video ticket.
internal data class CarPlusHudPair(val card: CarWithMapIdentity, val host: CarWithMapIdentity,
    val mapWindow: String, val hostWindow: String) {
    // Bare display records omit DPI. A density-only change can recreate the
    // card content without changing either window token.
    fun wire() = arrayOf(TAG, mapWindow, hostWindow) + card.wire() + host.wire() +
        arrayOf(card.carPlusDpi?.toString().orEmpty(), host.carPlusDpi?.toString().orEmpty())

    internal fun valid(): Boolean {
        fun anonymous(display: CarWithMapIdentity) = display.id > 0 && display.type == 5 &&
            display.uniqueId.isNotBlank() && display.name.isNotBlank() && display.ownerPackage.isEmpty() &&
            display.ownerUid == 1000 && display.width in 1..16384 && display.height in 1..16384 &&
            (display.carPlusDpi == null || display.carPlusDpi in 72..960) &&
            display.windowToken == null && display.carPlusHostToken == null && display.carPlusSplitHost == null &&
            display.carPlusMapLayer == null && display.carPlusHostLayer == null &&
            display.amapWindowToken == null && display.layerPackage == null && display.surfaceKey == null
        return anonymous(card) && anonymous(host) && card.id != host.id && card.uniqueId != host.uniqueId &&
            card.width <= host.width && card.height <= host.height &&
            (card.width < host.width || card.height < host.height) &&
            token.matches(mapWindow) && token.matches(hostWindow) && !mapWindow.equals(hostWindow, ignoreCase = true)
    }

    fun videoSource(mapLayer: String? = null, hostLayer: String? = null): CarWithMapIdentity? {
        fun validLayer(key: String?) = key == null ||
            (layer.matches(key) && key.substringAfter('.').any { it != '0' })
        if (!valid() || !validLayer(mapLayer) || !validLayer(hostLayer)) return null
        return card.copy(windowToken = mapWindow, carPlusHostToken = hostWindow, carPlusSplitHost = host,
            carPlusMapLayer = mapLayer, carPlusHostLayer = hostLayer)
    }

    // A stronger or weaker proof of the exact same windows must not reset Link guidance.
    fun matchesVideo(source: CarWithMapIdentity?): Boolean = source != null && source.carPlusSplitHost == host &&
        source.windowToken == mapWindow && source.carPlusHostToken == hostWindow && source.displayOnly() == card

    companion object {
        const val TAG = "carplus_hud_pair"
        const val VIDEO_TAG = "carplus_video_pair"
        const val FIELD_COUNT = 21
        const val VIDEO_FIELD_COUNT = FIELD_COUNT + 2
        private val token = Regex("[0-9a-fA-F]{1,16}")
        private val layer = Regex("""[0-9]{1,20}\.[0-9a-fA-F]{1,16}""")
        fun parse(fields: Array<String>): CarPlusHudPair? = decode(fields, TAG)?.takeIf { it.valid() }
        fun parseVideo(fields: Array<String>): CarWithMapIdentity? {
            if (fields.size != VIDEO_FIELD_COUNT) return null
            return decode(fields.copyOfRange(0, FIELD_COUNT), VIDEO_TAG)?.videoSource(
                fields[FIELD_COUNT].takeIf { it.isNotEmpty() }, fields[FIELD_COUNT + 1].takeIf { it.isNotEmpty() })
        }

        private fun decode(fields: Array<String>, tag: String): CarPlusHudPair? {
            if (fields.size != FIELD_COUNT || fields[0] != tag) return null
            fun display(start: Int, density: String): CarWithMapIdentity? {
                val value = CarWithMapIdentity.parse(fields.copyOfRange(start, start + 8), true) ?: return null
                if (density.isEmpty()) return value
                val dpi = density.toIntOrNull()?.takeIf { it in 72..960 } ?: return null
                return value.copy(carPlusDpi = dpi)
            }
            val card = display(3, fields[19]) ?: return null
            val host = display(11, fields[20]) ?: return null
            return CarPlusHudPair(card, host, fields[1], fields[2])
        }
    }
}

internal data class CarWithMapObservation(
    val source: CarWithMapIdentity?, val focused: Boolean?, val parentId: String?,
    val splitHud: CarPlusHudPair? = null,
) {
    companion object {
        fun parse(fields: Array<String>?, owner: String = CarWithSourceProvider.Xiaomi.packageName): CarWithMapObservation {
            if (fields != null && fields.firstOrNull() == CarPlusHudPair.TAG)
                return CarWithMapObservation(null, false, null,
                    if (owner == CarWithSourceProvider.Oppo.packageName) CarPlusHudPair.parse(fields) else null)
            if (fields != null && fields.firstOrNull() == CarPlusHudPair.VIDEO_TAG) {
                val source = if (owner == CarWithSourceProvider.Oppo.packageName &&
                    fields.size == CarPlusHudPair.VIDEO_FIELD_COUNT + 1 && fields.last() == "away")
                    CarPlusHudPair.parseVideo(fields.copyOfRange(0, CarPlusHudPair.VIDEO_FIELD_COUNT)) else null
                // The desktop has focus. A card must never count as a fullscreen entry.
                return CarWithMapObservation(source, false, null)
            }
            if (owner == CarWithSourceProvider.Xiaomi.packageName && fields?.size == 2 && fields[0] == "focused" && fields[1].isNotBlank())
                return CarWithMapObservation(null, true, fields[1])
            if (fields?.size == 2 && fields[0] == "away") return CarWithMapObservation(null, false, null)
            // Both Car+ ownership modes and system CarLife+ bind to a specific window.
            val system = owner in StartupRequirements.SYSTEM_MAP_PACKAGES
            val trackedCarPlus = owner == CarWithSourceProvider.Oppo.packageName
            val identitySize = when {
                owner == CarWithSourceProvider.Xiaomi.packageName &&
                    fields?.getOrNull(8)?.let { it.startsWith(CarWithMapIdentity.BAIDU_WINDOW) ||
                        it.startsWith(CarWithMapIdentity.MAP_WINDOW) ||
                        it.startsWith(CarWithMapIdentity.AMAP_WINDOW) } == true -> 9
                trackedCarPlus && fields?.getOrNull(4) == "" -> 10
                system || trackedCarPlus -> 9
                else -> 8
            }
            val hasFocus = fields?.size == identitySize + 1
            if (owner == CarWithSourceProvider.Xiaomi.packageName && hasFocus &&
                fields?.last() !in focusValues) return CarWithMapObservation(null, null, null)
            val identity = if (hasFocus) fields?.copyOfRange(0, identitySize) else fields
            val source = CarWithMapIdentity.parse(identity)
                ?.takeIf {
                    if (it.contentWindow) it.ownerPackage == owner && hasFocus && fields?.last() in focusValues &&
                        (system || it.xiaomiParent || fields?.last() == "away")
                    else if (it.amapWindowToken != null) it.ownerPackage == owner && hasFocus
                    else if (trackedCarPlus) hasFocus && fields?.last() in focusValues && it.boundCarPlusAmap
                    else it.ownerPackage == owner && (!system || hasFocus && it.windowToken != null)
                }
            val parent = source?.takeIf { it.xiaomiParent || owner != CarWithSourceProvider.Xiaomi.packageName }?.uniqueId
            val focused = when (fields?.takeIf { it.size == 1 || hasFocus }?.last()) {
                "focused" -> true.takeIf { parent != null }
                "away" -> false
                else -> null
            }
            return CarWithMapObservation(source, focused, parent)
        }
        private val focusValues = setOf("focused", "away", "unknown")
    }
}

/** A HUD reader only renews demand. Only the observer can renew a window proof. */
internal class CarWithHudMapDemand {
    companion object { const val PROOF_TIMEOUT_MS = 2_500L }
    @Volatile private var requestedUntil = 0L

    fun request(now: Long) { requestedUntil = now + 5_000L }
    fun clear() { requestedUntil = 0L }
    fun active(now: Long) = now < requestedUntil
    fun verified(sampledAt: Long, now: Long) = now - sampledAt in 0L until PROOF_TIMEOUT_MS

    class Proof(val generation: Long, @Volatile var sampledAt: Long)

    // The observer serializes publication. A query can start before the previous
    // proof expires but finish after it. That gap requires new guidance, even
    // when DisplayManager reports the same display, window and layer identifiers.
    fun confirm(previous: Proof?, request: Long, sampledAt: Long, finishedAt: Long): Proof? {
        if (!verified(sampledAt, finishedAt) || previous != null && sampledAt < previous.sampledAt) return null
        if (previous == null || !verified(previous.sampledAt, finishedAt)) return Proof(request, sampledAt)
        previous.sampledAt = sampledAt
        return previous
    }
}

// A capture can notice a layer replacement before the observer does. Remember
// only the previous HUD identity until the next observation. This is never a
// published HUD proof or a video ticket. All calls run under the observer lock.
internal class CarPlusHudHandoff {
    private class Previous(val source: CarWithMapIdentity, val service: Any, val access: Any,
        val proof: CarWithHudMapDemand.Proof)
    private var previous: Previous? = null

    fun retire(ticket: CarWithMapBindingState.Binding<*>, proof: CarWithHudMapDemand.Proof?) {
        previous = if (ticket.source.carPlusSplitHost != null && proof != null)
            Previous(ticket.source, ticket.service, ticket.access,
                CarWithHudMapDemand.Proof(proof.generation, proof.sampledAt)) else null
    }

    fun clear() { previous = null }

    // Even an empty or different observation ends the handoff. The caller
    // still checks the original proof's age at completion via demand.confirm.
    fun take(service: Any, access: Any, source: CarWithMapIdentity?, pair: CarPlusHudPair?): CarWithHudMapDemand.Proof? {
        val old = previous ?: return null
        clear()
        if (service !== old.service || access !== old.access) return null
        return old.proof.takeIf { source?.sameSplitWindows(old.source) == true || pair?.matchesVideo(old.source) == true }
    }
}

/** Written by the serialized observer. A missed sample withdraws permission without inventing a new page entry. */
internal class CarWithForegroundEntry {
    private var display: String? = null
    private var revision = 0L
    @Volatile var current = 0L
        private set

    fun observe(focused: Boolean?, parentId: String?) {
        if (focused == false) display = null
        if (focused != true || parentId.isNullOrBlank()) {
            current = 0
            return
        }
        if (display != parentId) {
            display = parentId
            revision++
        }
        current = revision
    }
}

/** Only one current observation. A retired Binder call may still occupy the other worker. */
internal class CarWithMapProbes {
    private val outstanding = mutableSetOf<Long>()
    private var current: Long? = null

    @Synchronized fun available() = current == null && outstanding.size < 2
    @Synchronized fun start(id: Long): Boolean {
        if (!available() || !outstanding.add(id)) return false
        current = id
        return true
    }
    @Synchronized fun retire(id: Long? = null) {
        if (id == null || current == id) current = null
    }
    @Synchronized fun finish(id: Long) {
        outstanding.remove(id)
        retire(id)
    }
}

internal class CarWithMapBindingState<T : Any> {
    class Binding<T : Any>(val source: CarWithMapIdentity, val service: T, val access: Any,
                           val generation: Long = generations.incrementAndGet())
    private val lock = StampedLock()
    @Volatile var current: Binding<T>? = null
        private set
    fun update(source: CarWithMapIdentity, service: T, access: Any = service): Binding<T> {
        val stamp = lock.writeLock()
        try {
            return current?.takeIf { it.source == source && it.service === service && it.access === access }
                ?: Binding(source, service, access).also { current = it }
        } finally { lock.unlockWrite(stamp) }
    }
    // A new encoder can open the same display after stopUI. Keep the advertised
    // card number but fence late capture failures and write permits from its predecessor.
    fun forEncoder(expected: Binding<T>): Binding<T>? {
        val stamp = lock.writeLock()
        try {
            if (current !== expected) return null
            return Binding(expected.source, expected.service, expected.access, expected.generation).also { current = it }
        } finally { lock.unlockWrite(stamp) }
    }

    fun clearIfCurrent(expected: Binding<T>? = null): Boolean {
        val stamp = lock.writeLock()
        try {
            if (expected != null && current !== expected) return false
            current = null
            return true
        } finally { lock.unlockWrite(stamp) }
    }

    fun clear() { clearIfCurrent() }
    fun isCurrent(binding: Binding<T>) = current === binding

    // Called under the observer's lifecycle lock. Rediscovering the same
    // surface keeps its ticket, but supersedes a pending capture's failure.
    fun clearAfterCapture(binding: Binding<T>, captureRevision: Long, currentRevision: Long): Boolean =
        (captureRevision == currentRevision || !binding.source.requiresWindowProof) &&
            clearIfCurrent(binding)

    // This runs on the bounded verifier, outside the native writer and the local
    // write lock. An identical display after a reconnect still has a new ticket.
    inline fun verifyWindow(binding: Binding<T>, matches: (CarWithMapIdentity) -> Boolean): Boolean {
        if (!isCurrent(binding)) return false
        if (!binding.source.requiresWindowProof) return true
        return matches(binding.source) && isCurrent(binding)
    }
    fun acquireWrite(binding: Binding<T>): Long {
        val stamp = lock.tryReadLock()
        if (stamp == 0L || current === binding) return stamp
        lock.unlockRead(stamp)
        return 0L
    }
    fun releaseWrite(stamp: Long) { if (stamp != 0L) lock.unlockRead(stamp) }
    private companion object { val generations = AtomicLong() }
}
