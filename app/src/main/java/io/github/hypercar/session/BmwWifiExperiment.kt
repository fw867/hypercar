package io.github.hypercar.session

internal object BmwWifiExperiment {
    const val SOURCE = "developer-bmw-wifi"

    fun endpoint(saved: String, ssid: String?, target: String?, paired: String?, proof: String?): Pair<String, Int>? {
        if (target.isNullOrBlank() || !target.equals(paired, true) || !target.equals(proof, true)) return null
        return RememberedAirplayEndpoint.parse(saved, ssid)
    }
}
