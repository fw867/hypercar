package io.github.hypercar.net

/** Station identity, never the AP's BSSID. Shell evidence must match this Network's IP. */
internal object WifiStationIdentity {
    fun normalize(value: String?): String? = CarNetworkReuse.mac(value)?.takeIf {
        it.substringBefore(':').toInt(16) and 1 == 0
    }

    // Only interpolate a kernel interface name from this Network, never guess wlan0/wlan1.
    fun stationInterface(name: String?): String? = name?.takeIf {
        it.matches(Regex("[a-zA-Z0-9][a-zA-Z0-9_.-]{0,14}"))
    }

    fun fromLinkLocal(addresses: Collection<java.net.InetAddress>): String? =
        addresses.filterIsInstance<java.net.Inet6Address>().filter { it.isLinkLocalAddress }
            .mapNotNull { ip ->
                val b = ip.address
                if (b[11] != (-1).toByte() || b[12] != (-2).toByte()) return@mapNotNull null
                val bytes = listOf(b[8].toInt() xor 2, b[9].toInt(), b[10].toInt(),
                    b[13].toInt(), b[14].toInt(), b[15].toInt())
                normalize(bytes.joinToString(":") { (it and 255).toString(16).padStart(2, '0') })
            }.distinct().singleOrNull()

    fun fromStatus(status: String, localAddresses: Set<String>): String? {
        if (localAddresses.isEmpty()) return null
        val quoted = Regex("\"(?:\\\\.|[^\"\\\\])*\"")
        val mac = Regex("(?:^|,\\s*)MAC:\\s*([0-9a-fA-F:]{17})(?=,|$)")
        val ip = Regex("(?:^|,\\s*)IP:\\s*/?([^,\\s]+)(?=,|$)")
        return status.lineSequence().filter { it.startsWith("WifiInfo: ") }.mapNotNull { line ->
            val fields = quoted.replace(line.removePrefix("WifiInfo: "), "")
            val address = ip.findAll(fields).toList().singleOrNull()?.groupValues?.get(1)
            if (address !in localAddresses) null else
                mac.findAll(fields).toList().singleOrNull()?.groupValues?.get(1)?.let(::normalize)
        }.toList().singleOrNull()
    }
}
