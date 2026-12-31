package io.github.hypercar.core

import org.junit.Assert.*
import org.junit.Test

class PipelineDiagnosticsTest {
    @Test fun bmwTrackSnapshotNeedsItsOwnWifiIdentityAndBothEdgeCounters() {
        val keys = """{"descriptor":"both","next":1,"previous":0,"silent_peer":true}"""
        fun parse(id: Long, raw: String) = PipelineDiagnostics.parse(
            """{"generation":9,"wifi_id":$id,"bmw_track_hid":$raw}"""
        )!!.bmwTrackHid
        assertEquals(PipelineDiagnostics.BmwTrackHid(8, "both", 1, 0, true), parse(8, keys))
        assertEquals(0L, parse(8, """{"next":0,"previous":0,"ready_generation":0}""")!!.readyGeneration)
        assertNull(parse(8, """{"next":0,"previous":0,"ready_generation":-1}""")!!.readyGeneration)
        assertNull(parse(0, keys))
        assertNull(parse(8, """{"next":1}"""))
        assertNull(parse(8, "null"))
        assertEquals("unknown", parse(8, keys.replace("both", "unexpected"))!!.descriptor)
    }

    @Test fun videoOutputModeAppearsOnlyWhileTheCurrentMainStreamIsReady() {
        fun snapshot(mode: String?, stream: String = "READY") = PipelineDiagnostics.parse(
            """{"generation":1,"screen_owned":true,"video_stream":"$stream","video_output_mode":${mode?.let { "\"$it\"" } ?: "null"}}"""
        )!!

        assertEquals(VideoOutputMode.PASSTHROUGH, snapshot("passthrough").currentVideoOutputMode)
        val transcoded = snapshot("transcoded")
        assertEquals(VideoOutputMode.TRANSCODED, transcoded.currentVideoOutputMode)
        assertEquals(VideoOutputMode.SELF_DRAWN, snapshot("self_drawn").currentVideoOutputMode)
        assertNull(transcoded.copy(active = false).currentVideoOutputMode)
        assertNull(transcoded.copy(screenOwned = false).currentVideoOutputMode)
        assertNull(snapshot("transcoded", "REBUILDING").currentVideoOutputMode)
        assertNull(snapshot("transcoded", "FAILED").currentVideoOutputMode)
        assertNull(snapshot("future").currentVideoOutputMode)
        assertNull(snapshot(null).currentVideoOutputMode)
    }

    @Test fun buffered_label_tracks_the_active_main_sender_through_fallback_and_stop() {
        fun snapshot(type: Int?, ready: Boolean = true) = PipelineDiagnostics.parse(
            """{"generation":1,"audio_ready":$ready,"audio_codec":"AAC","main_audio_stream_type":$type}"""
        )!!
        val buffered = snapshot(103)
        assertEquals("通道就绪 · mainBuffered", buffered.audioChannelLabel)
        assertFalse(buffered.copy(active = false).audioChannelLabel.contains("mainBuffered"))
        assertEquals("未就绪", snapshot(103, ready = false).audioChannelLabel)
        for (type in listOf(102, 100, null)) {
            assertEquals("通道就绪", snapshot(type).audioChannelLabel)
        }
    }

    @Test fun declared_screen_and_written_video_are_independent() {
        val pending = PipelineDiagnostics.parse("""{"generation":1,"display_size":[2400,1080]}""")!!
        assertEquals("2400×1080", pending.displaySize)
        assertEquals("2400×1080", pending.displayDeclarationLabel)
        assertNull(pending.videoFormat)
        val declared = PipelineDiagnostics.parse(
            """{"generation":1,"display_size":[2400,1080],"display_max_fps":30,"video_requested_fps":60,"video_actual_fps":24}"""
        )!!
        assertEquals("2400×1080 · 30 FPS", declared.displayDeclarationLabel)
        assertEquals("待获取", declared.copy(displaySize = null).displayDeclarationLabel)
        for ((codec, label) in listOf("hevc" to "HEVC", "h264" to "H.264")) {
            val video = PipelineDiagnostics.parse("""{"generation":1,"display_size":[2400,1080],"video_format":{"codec":"$codec","width":1920,"height":720}}""")!!
            assertEquals("1920×720 $label", video.videoFormat)
        }
    }
    @Test fun audio_format_is_actual_negotiated_codec_and_rate_can_be_zero_or_unknown() {
        val pcm=PipelineDiagnostics.parse("""{"generation":1,"audio_ready":true,"audio_codec":"PCM","audio_kbps":1536}""")!!
        assertEquals("PCM",pcm.audioCodec);assertEquals(1536L,pcm.audioKbps)
        val aac=PipelineDiagnostics.parse("""{"generation":2,"audio_ready":true,"audio_codec":"AAC","audio_kbps":0}""")!!
        assertEquals("AAC",aac.audioCodec);assertEquals(0L,aac.audioKbps)
        val old=PipelineDiagnostics.parse("""{"generation":3,"audio_ready":true}""")!!
        assertEquals("",old.audioCodec);assertNull(old.audioKbps)
        val invalid=PipelineDiagnostics.parse("""{"generation":4,"audio_codec":"auto","audio_kbps":-1}""")!!
        assertEquals("",invalid.audioCodec);assertNull(invalid.audioKbps)
    }
    @Test fun control_and_transport_do_not_confirm_receiver_presentation() {
        val control = PipelineDiagnostics(generation=1,active=true,controlReady=true,
            recordAccepted=true,resourcesAccepted=true,audioReady=true)
        assertEquals("等待车机交出主屏",control.activationLabel)
        val video=control.copy(screenOwned=true,screenSetupAccepted=true,videoChannelReady=true)
        assertEquals("等待首帧写出",video.activationLabel)
        assertEquals("视频已写出 · 车机显示待确认",video.copy(writtenFrames=4187).activationLabel)
        // No Wi-Fi iAP2 readiness requirement is imposed on PC or other receivers.
        assertEquals("视频已写出 · 车机显示待确认",video.copy(writtenFrames=1,wifiIap2="WAIT_PEER_LONG").activationLabel)
        assertEquals("主屏已交还车机",video.copy(videoStream="PAUSED",screenOwned=false).activationLabel)
    }
    @org.junit.Test fun recordAcceptanceIsIndependentOfControlAndVideoReadiness() {
        val p = PipelineDiagnostics.parse("""{"generation":7,"control_ready":false,"record_accepted":true,"resources_accepted":false,"screen_setup_accepted":false,"video_channel_ready":false}""")!!
        org.junit.Assert.assertTrue(p.recordAccepted)
        org.junit.Assert.assertFalse(p.controlReady)
        org.junit.Assert.assertFalse(p.resourcesAccepted)
        org.junit.Assert.assertFalse(p.screenSetupAccepted)
        org.junit.Assert.assertFalse(p.videoChannelReady)
    }

    @Test fun queueAndCumulativeRetransmitsDoNotTurnHealthyTransportRed() {
        val p=PipelineDiagnostics.parse("""{"generation":11,"control_ready":true,"wifi_iap2":"READY_TRANSPORT","video_stream":"READY","audio_ready":true,"timing":{"requests":20,"replies":20},"video_tcp":{"state":1,"acked_bytes":8192,"outq_bytes":1024,"total_retrans":9}}""")!!
        assertEquals(PipelineStatus.SUCCESS,p.controlStatus)
        assertEquals(PipelineStatus.SUCCESS,p.wifiStatus)
        assertEquals(PipelineStatus.SUCCESS,p.videoStatus)
        assertEquals(PipelineStatus.SUCCESS,p.audioStatus)
        assertEquals(PipelineStatus.SUCCESS,p.timingStatus)
        assertEquals(PipelineStatus.SUCCESS,p.tcpStatus)
    }
    @Test fun waitingBorrowedScreenAndSynOnlyCounterAreNotFailures() {
        val p=PipelineDiagnostics(generation=12,active=true,wifiIap2="WAIT_PEER_LONG",
            screenOwned=false,videoStream="PAUSED",tcpState=1,tcpAckedBytes=1)
        assertEquals(PipelineStatus.NEUTRAL,p.controlStatus)
        assertEquals(PipelineStatus.NEUTRAL,p.wifiStatus)
        assertEquals(PipelineStatus.NEUTRAL,p.videoStatus)
        assertEquals(PipelineStatus.NEUTRAL,p.audioStatus)
        assertEquals(PipelineStatus.NEUTRAL,p.timingStatus)
        assertEquals(PipelineStatus.NEUTRAL,p.tcpStatus)
    }
    @Test fun explicitFailuresAreRedButEndedSnapshotsAreNeutral() {
        val p=PipelineDiagnostics.parse("""{"generation":13,"wifi_iap2":"FAILED","video_stream":"FAILED","timing":{"requests":20,"replies":19,"send_errors":1,"receive_errors":2},"video_tcp":{"state":8,"acked_bytes":8192,"info_errno":null}}""")!!
        assertEquals(1L,p.timingSendErrors);assertEquals(2L,p.timingReceiveErrors)
        assertEquals(PipelineStatus.ERROR,p.wifiStatus)
        assertEquals(PipelineStatus.ERROR,p.videoStatus)
        assertEquals(PipelineStatus.ERROR,p.timingStatus)
        assertEquals(PipelineStatus.ERROR,p.tcpStatus)
        assertEquals(PipelineStatus.ERROR,p.copy(tcpState=1,tcpInfoError=9).tcpStatus)
        val old=p.copy(active=false)
        assertEquals(PipelineStatus.NEUTRAL,old.wifiStatus)
        assertEquals(PipelineStatus.NEUTRAL,old.videoStatus)
        assertEquals(PipelineStatus.NEUTRAL,old.timingStatus)
        assertEquals(PipelineStatus.NEUTRAL,old.tcpStatus)
    }
    @Test fun preservesUnknownOwnershipAndDoesNotInferSignalFromRtp() {
        val p = PipelineDiagnostics.parse("""{"generation":7,"control_ready":true,"screen_owned":null,"wifi_iap2":"WAIT_PEER_LONG","audio_packets_written":1000,"audio_signal_packets":0,"video_frames_written":200} """)!!
        assertNull(p.screenOwned)
        assertEquals("尚无车机首包", p.wifiLabel)
        assertEquals(1000L, p.audioPackets)
        assertEquals(0L, p.signalPackets)
        assertEquals(200L, p.writtenFrames)
    }
    @Test fun readsReceiverOwnershipAndRejectsInvalidSnapshots() {
        assertEquals(false, PipelineDiagnostics.parse("""{"generation":8,"screen_owned":false}""")!!.screenOwned)
        assertNull(PipelineDiagnostics.parse("{}"))
        assertNull(PipelineDiagnostics.parse("""{"generation":0}"""))
        assertNull(PipelineDiagnostics.parse("not json"))
    }
    @Test fun readsTimingAndPreservesUnavailableTcpCounters() {
        val p = PipelineDiagnostics.parse("""{"generation":9,"timing":{"requests":12,"replies":11,"reply_age_ms":2200},"video_tcp":{"acked_bytes":4096,"outq_bytes":0,"total_retrans":null,"age_ms":300}}""")!!
        assertEquals(12L, p.timingRequests)
        assertEquals(11L, p.timingReplies)
        assertEquals(2200L, p.timingReplyAgeMs)
        assertEquals(4096L, p.tcpAckedBytes)
        assertEquals(0L, p.tcpQueuedBytes)
        assertNull(p.tcpRetransmissions)
        assertEquals(300L, p.tcpSampleAgeMs)
        assertTrue(p.tcpLabel.contains("未知"))
        val old = PipelineDiagnostics.parse("""{"generation":10}""")!!
        assertNull(old.tcpAckedBytes)
        assertNull(old.timingReplyAgeMs)
        assertTrue(old.timingLabel.contains("最近 无"))
    }
}
