package io.github.hypercar.session

import io.github.hypercar.core.PipelineDiagnostics
import io.github.hypercar.settings.PhoneMacSource

/** Immutable evidence from this ID8.5 control socket. Never use it to tear down a link or claim a screen. */
internal class BmwHandoffDiagnostics(
    private val discovery: Boolean,
    private val invited: Boolean,
    private val source: PhoneMacSource?,
    private val matched: Boolean,
    private val stationKnown: Boolean,
) {
    fun annotate(p: PipelineDiagnostics): PipelineDiagnostics {
        // A 200 for disableBluetooth and even live type 110 video do not establish Wi-Fi iAP2.
        if (!discovery || invited || source != PhoneMacSource.GENERATED || matched ||
            !p.active || !p.recordAccepted || !p.controlReady || p.wifiIap2 != "WAIT_PEER_LONG") return p
        return p.copy(checkBmwBluetoothAddress = true)
    }

    fun summary(p: PipelineDiagnostics): String =
        "discovery=$discovery invited=$invited identity=${source ?: "unknown"} controller_match_evidence=$matched " +
            "station_known=$stationKnown wifi_phase=${p.wifiIap2} screen_phone=${p.screenOwned} " +
            "tcp_frames=${p.writtenFrames} check_bt_address=${p.checkBmwBluetoothAddress}"
}
