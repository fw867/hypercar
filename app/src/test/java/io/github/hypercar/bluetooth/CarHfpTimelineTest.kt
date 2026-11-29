package io.github.hypercar.bluetooth

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CarHfpTimelineTest {
    @Test fun leavingCallModeDoesNotLogAProvenScoRelease() {
        assertEquals("hfp_route_unknown", CarHfpTimeline.bridgeEvent(
            "CALL-AUDIO: target car SCO status unknown"))
        assertEquals("hfp_route_released", CarHfpTimeline.bridgeEvent(
            "CALL-AUDIO: target car SCO no longer active"))
    }

    @Test fun distinguishesHandoffWriteReadyAndAudioConfirmation() {
        assertEquals("disable_bluetooth_written", CarHfpTimeline.nativeEvent(
            "HFP-NATIVE: disable_bluetooth_written mono_ms=12 rtsp=8 cseq=3 path=mgu"))
        assertEquals("disable_bluetooth_written", CarHfpTimeline.nativeEvent(
            "HFP-NATIVE: disable_bluetooth_written mono_ms=12 rtsp=8 cseq=3 path=generic"))
        assertEquals("disable_bluetooth_reply", CarHfpTimeline.nativeEvent(
            "HANDOFF: MGU disableBluetooth rtsp_status=200 business_status=Some(0)"))
        assertNull(CarHfpTimeline.nativeEvent("WIFI-IAP#12: authentication accepted"))
        assertEquals("wifi_iap2_ready", CarHfpTimeline.nativeEvent(
            "HFP-NATIVE: wifi_iap2_ready mono_ms=15 iap=12 generation=3"))
        assertEquals("airplay_call_setup", CarHfpTimeline.nativeEvent("CALL-AUDIO: telephony SETUP ready type=100"))
        assertEquals("airplay_car_confirmed_audio", CarHfpTimeline.nativeEvent(
            "CALL-AUDIO: car confirmed telephony downlink RTP stream=123"))
    }

    @Test fun delayedOrInvertedSnapshotsCannotRepresentTheCheckpoint() {
        assertTrue(CarHfpTimeline.sampleFresh(1000, 1500))
        assertFalse(CarHfpTimeline.sampleFresh(1000, 1501))
        assertFalse(CarHfpTimeline.sampleFresh(1000, 999))
    }
}
