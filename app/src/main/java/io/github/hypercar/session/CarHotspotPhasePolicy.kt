package io.github.hypercar.session

/** Blocks cached CAR-WIFI-RESUME until Bluetooth Phase 1 (0x5702/0x5703) completes. */
internal object CarHotspotPhasePolicy {
    fun cacheResumeBlockReason(awaitBluetoothPhase1: Boolean, outboundIap2Active: Boolean, outboundHasFreshWifiCredentials: Boolean): String? =
        when {
            awaitBluetoothPhase1 -> "await_bluetooth_phase1"
            outboundIap2Active && !outboundHasFreshWifiCredentials -> "outbound_iap2_in_progress"
            else -> null
        }
}