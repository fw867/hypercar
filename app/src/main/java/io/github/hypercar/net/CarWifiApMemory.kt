package io.github.hypercar.net

import io.github.hypercar.session.PairingEvidence
import java.util.Base64

/** A successful session's AP is a join hint for the same receiver and exact SSID. */
internal object CarWifiApMemory {
    data class AccessPoint(val bssid: String, val frequency: Int?)
    data class StatusStation(val ssid: String, val address: String, val ap: AccessPoint)

    fun key(receiver: String?, ssid: String): String? {
        val car = PairingEvidence.receiverKey(receiver) ?: return null
        if (ssid.isBlank()) return null
        val name = Base64.getUrlEncoder().withoutPadding().encodeToString(ssid.toByteArray(Charsets.UTF_8))
        return "car_hotspot_ap.$car.$name"
    }

    fun normalize(bssid: String?): String? = WifiStationIdentity.normalize(bssid)

    fun matchesAdvertised(expected: String?, observed: String?, exactRequest: String? = null): Boolean =
        expected == null || (normalize(observed) ?: exactRequest) == expected

    fun observed(bssid: String?, frequency: Int?): AccessPoint? =
        normalize(bssid)?.let { AccessPoint(it, frequency?.takeIf { mhz -> mhz in 2400..7125 }) }

    fun decode(value: String?): AccessPoint? =
        value?.let { observed(it.substringBefore('|'), it.substringAfter('|', "").toIntOrNull()) }

    fun encode(ap: AccessPoint): String = ap.frequency?.let { "${ap.bssid}|$it" } ?: ap.bssid

    /** A redacted station cannot be identified by the first name in a multi-STA dump. */
    fun singleConnectedSsid(status: String): String? {
        val header = Regex("""(?:Wi-?Fi is )?connected to "([^"]+)"""", RegexOption.IGNORE_CASE)
        val name = status.lineSequence().mapNotNull { header.matchEntire(it.trim())?.groupValues?.get(1) }
            .singleOrNull()?.let(CarWifiPolicy::visibleSsid) ?: return null
        val stations = status.lineSequence().map { it.trim() }.filter { it.startsWith("WifiInfo: SSID: ") }.toList()
        if (stations.isEmpty()) return name
        val station = stations.singleOrNull() ?: return null
        return name.takeIf { station.startsWith("WifiInfo: SSID: \"$name\",") &&
            station.substringAfter("\",").split(',').any { it.trim() == "Supplicant state: COMPLETED" } }
    }

    /** Shell WifiInfo can describe another STA: match the exact SSID and a unique local address. */
    fun recordFromStatus(status: String, localAddresses: Set<String>, expectedSsid: String): AccessPoint? =
        stationsFromStatus(status).filter { it.ssid == expectedSsid && it.address in localAddresses }.singleOrNull()?.ap

    fun stationsFromStatus(status: String): List<StatusStation> {
        val quoted = Regex("\"(?:\\\\.|[^\"\\\\])*\"")
        val ip = Regex("(?:^|,\\s*)IP:\\s*/?([^,\\s]+)(?=,|$)")
        val completed = Regex("(?:^|,\\s*)Supplicant state:\\s*COMPLETED(?=,|$)")
        val frequency = Regex("(?:^|,\\s*)Frequency:\\s*(\\d+)\\s*MHz(?=,|$)", RegexOption.IGNORE_CASE)
        val header = "WifiInfo: SSID: "
        return status.lineSequence().filter { it.startsWith(header) }.mapNotNull { line ->
            val fieldsWithSsid = line.removePrefix(header)
            val name = quoted.matchAt(fieldsWithSsid, 0) ?: return@mapNotNull null
            val ssid = CarWifiPolicy.visibleSsid(name.value.removeSurrounding("\"")) ?: return@mapNotNull null
            if (fieldsWithSsid.getOrNull(name.range.last + 1) != ',') return@mapNotNull null
            val fields = quoted.replace(fieldsWithSsid.substring(name.range.last + 1), "")
            val address = ip.findAll(fields).toList().singleOrNull()?.groupValues?.get(1)
            if (address == null || !completed.containsMatchIn(fields)) return@mapNotNull null
            val ap = observed(CarNetworkReuse.parseBssid(line),
                frequency.findAll(fields).singleOrNull()?.groupValues?.get(1)?.toIntOrNull()) ?: return@mapNotNull null
            StatusStation(ssid, address, ap)
        }.toList()
    }
}
