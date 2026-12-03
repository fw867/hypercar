package io.github.hypercar.settings

import io.github.hypercar.core.LinkState
import io.github.hypercar.core.PipelineDiagnostics
import io.github.hypercar.core.SessionSnapshot
import io.github.hypercar.core.VideoStats
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class VideoPerformanceTest {
    private val request = VideoEncodingPlan.fit(2736, 800, 60)
    private val car = "AA:BB:CC:DD:EE:01"

    @Test fun activeModeIsComparedWithTheReceiverCappedRequest() {
        val capped = request.withReceiverMaxFps(30)
        assertEquals(VideoPerformance.SMOOTH, VideoPerformance.forEncoder(capped, capped, VideoEncoderMode.HARDWARE_ONLY))
        assertEquals(VideoPerformance.VERY_CHOPPY, VideoPerformance.forEncoder(request,
            VideoEncodingPlan.fit(1280, 374, 30), VideoEncoderMode.HARDWARE_ONLY))
    }

    @Test fun gradeReflectsTheActualRateAndSoftwareFallback() {
        val reduced = request.copy(fps = 30)
        assertEquals(VideoPerformance.STUTTER_WHILE_INTERACTING,
            VideoPerformance.forEncoder(request, reduced, VideoEncoderMode.HARDWARE_ONLY))
        assertEquals(VideoPerformance.VERY_CHOPPY,
            VideoPerformance.forEncoder(request, reduced, VideoEncoderMode.SOFTWARE_ONLY))
    }

    @Test fun lateReceiverLimitReclassifiesTheSameLocalEncodingWithoutUsingNetworkStatistics() {
        val selected = VideoEncodingSelection(request, request.copy(fps = 30), VideoEncoderMode.HARDWARE_ONLY, 60,
            realtimeGuaranteed = true)
        val capped = VideoReceiverTarget("car_ui", 2736, 800, 30, car)
        val snapshot = SessionSnapshot(link = LinkState.Connected("car", 0),
            videoSourceStatus = VideoSourceStatus("car_ui", car, encoding = selected), receiverVideoTarget = capped)
        val jitter = snapshot.copy(pipeline = PipelineDiagnostics(videoStream = "REBUILDING", tcpRetransmissions = 50),
            video = VideoStats(fps = 2))
        assertEquals(VideoPerformance.STUTTER_WHILE_INTERACTING, selected.performance(null))
        assertEquals(VideoPerformance.SMOOTH, jitter.videoSourceStatusFor("car_ui", car)!!.performance(capped))
    }

    @Test fun startingAnEncoderWithUnknownRealtimeThroughputDoesNotMakeTheAssessmentSmooth() {
        val capped = request.withReceiverMaxFps(30)
        val selected = VideoEncodingSelection(capped, capped, VideoEncoderMode.HARDWARE_ONLY, 60,
            realtimeGuaranteed = false)
        assertEquals(VideoPerformance.VERY_CHOPPY, selected.performance(null))
        assertEquals(VideoPerformance.VERY_CHOPPY, selected.performance(VideoReceiverTarget("car_ui", 2736, 800, 30, car)))
    }

    @Test fun assessmentCannotReuseAnotherSourceOrAnOldReceiversLimits() {
        val target = VideoReceiverTarget("car_ui", 2736, 800, 24, car)
        val snapshot = SessionSnapshot(link = LinkState.Connected("car", 0),
            videoSourceStatus = VideoSourceStatus("car_ui", car, unavailable = true), receiverVideoTarget = target)
        assertNull(snapshot.receiverTargetFor("carwith"))
        assertNull(snapshot.videoSourceStatusFor("carwith", car))
        assertNull(snapshot.videoSourceStatusFor("car_ui", "AA:BB:CC:DD:EE:02"))
        assertNull(snapshot.videoSourceStatusFor("car_ui", null))
        assertNull(snapshot.copy(link = LinkState.Idle).receiverTargetFor("car_ui"))
        assertNull(snapshot.copy(link = LinkState.Idle).videoSourceStatusFor("car_ui", car))
        assertNull(snapshot.copy(link = LinkState.Negotiating("new receiver")).videoSourceStatusFor("car_ui", car))
        assertEquals(24, snapshot.receiverTargetFor("car_ui")!!.applyTo(request).fps)
        assertEquals(VideoPerformance.CANNOT_START, snapshot.videoSourceStatusFor("car_ui", car.lowercase())!!.performance(target))
        assertNull(snapshot.clearVideoAssessment().videoSourceStatus)
    }

    @Test fun rebuildingSourceWithoutAnActiveEncoderTakesPrecedenceOverTheCachedEstimate() {
        val target = VideoReceiverTarget("car_ui", 2736, 800, 30, car)
        val selection = VideoEncodingSelection(request, request.copy(fps = 30), VideoEncoderMode.HARDWARE_ONLY, 60,
            realtimeGuaranteed = true)
        val running = SessionSnapshot(link = LinkState.Connected("car", 0), receiverVideoTarget = target,
            videoSourceStatus = VideoSourceStatus("car_ui", car, encoding = selection))
        val rebuilding = running.copy(videoSourceStatus = VideoSourceStatus("car_ui", car))
        assertEquals(VideoPerformance.SMOOTH, running.videoSourceStatusFor("car_ui", car)!!.performance(target))
        assertNull(rebuilding.videoSourceStatusFor("car_ui", car)!!.performance(target))
    }
}
