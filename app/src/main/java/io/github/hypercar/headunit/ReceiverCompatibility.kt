package io.github.hypercar.headunit

/** Actual receiver identity overrides the manually selected vehicle profile for desktop testing. */
internal object ReceiverCompatibility {
    private val nbtEvo = Regex("""\bnbt[-_ ]?evo\b""", RegexOption.IGNORE_CASE)

    fun suggestBmwId6(profileId: String?, model: String?): Boolean =
        (profileId == HeadUnitProfiles.BMW_ID85.id || profileId == HeadUnitProfiles.BMW_ID9.id) &&
            model != null && nbtEvo.containsMatchIn(model)

    private val m2ProBluetoothName = Regex("M2PRO(?:-[0-9A-F]{4})?", RegexOption.IGNORE_CASE)

    fun useM2ProHandoff(profileId: String, bondedPeerName: String?): Boolean =
        profileId == HeadUnitProfiles.MOTORCYCLE_ID &&
            bondedPeerName?.trim()?.matches(m2ProBluetoothName) == true

    fun isDesktopReceiver(profileId: String, receiverIdentity: String?): Boolean {
        val identity = receiverIdentity.orEmpty().lowercase()
        return profileId == "winplay" || identity.contains("winplay") || identity.contains("diplay")
    }
    fun matchesAirplayService(profileId: String, receiverIdentity: String?, instance: String, model: String?): Boolean {
        val actual = receiverIdentity.orEmpty().lowercase()
        val service = "$instance ${model.orEmpty()}".lowercase()
        return when {
            actual.contains("diplay") || actual.contains("xcertplay") -> service.contains("diplay") || service.contains("xcertplay")
            profileId == "winplay" || actual.contains("winplay") -> service.contains("winplay")
            else -> true
        }
    }
    fun useBmwBootstrap(selectedProfileId: String, receiverIdentity: String?): Boolean {
        val usesBmwProtocol = selectedProfileId == HeadUnitProfiles.MOTORCYCLE_ID ||
            (selectedProfileId.startsWith("bmw") && selectedProfileId != "bmw_id9" && selectedProfileId != "bmw_id6")
        return usesBmwProtocol && !isDesktopReceiver(selectedProfileId, receiverIdentity)
    }
}
