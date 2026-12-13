package io.github.hypercar.navigation

import io.github.hypercar.iap2.Iap2Csm
import io.github.hypercar.iap2.Iap2Messages
import io.github.hypercar.iap2.RouteGuidanceSession
import org.junit.Assert.*
import org.junit.Test

class DebugHudDriveTest {
    @Test fun testDriveExercisesLinkAndRealHudPublication() {
        val drive = DebugHudDrive(10_000)
        val session = RouteGuidanceSession {}
        session.declareReceiveSupport(true, laneGuidanceSupported = true, maneuverTextLimits = mapOf(
            42 to Iap2Messages.GuidanceTextLimits(null, null, 128, maneuverCapacity = 2)))
        session.handle(Iap2Csm.Frame(0x5200, Iap2Csm.u16(0, 42) +
            Iap2Csm.param(1, byteArrayOf()) + Iap2Csm.param(2, byteArrayOf())))
        for (tick in 0..29) {
            val time = 10_000L + 1000L * tick
            val cue = requireNotNull(drive.sample(time)) { "missing tick $tick" }
            assertEquals(cue, drive.sample(time + 50))
            val batch = session.updates(time, true, cue)
            val idle = session.updates(time + 100, true, cue)
            if (tick == 0) {
                assertEquals(3, cue.lanes.size)
                assertTrue(batch.any { it.messageId == 0x5204 })
                assertTrue(batch.any { it.messageId == 0x5202 })
                assertTrue(batch.any { it.messageId == 0x5201 })
            }
            val signal = when (tick) {
                in 3..6 -> "红灯" + (7 - tick) + "秒"
                7 -> "黄灯1秒"
                in 8..9 -> "绿灯" + (10 - tick) + "秒"
                else -> null
            }
            assertEquals("tick $tick", signal, cue.hudSignal?.text)
            if (signal != null) {
                val desc = (batch + idle).filter { it.messageId == 0x5202 }.map { frame ->
                    Iap2Csm.parseParams(frame.body).first { it.id == 2 }.value.decodeToString()
                }
                assertTrue("tick $tick $desc", desc.any { it.contains(signal) && it.contains("左转") })
            }
            when (tick) {
                in 0..9, in 23..26 -> assertEquals(1, cue.maneuver)
                in 10..12 -> assertEquals(2, cue.maneuver)
                in 13..15 -> assertEquals(3, cue.maneuver)
                in 16..18 -> assertEquals(5, cue.state)
                in 19..22 -> assertEquals(6, cue.maneuver)
                else -> assertEquals(0, cue.state)
            }
            if (tick == 10) {
                assertTrue(cue.lanes.isEmpty())
                assertTrue(batch.any { it.messageId == 0x5202 })
            }
        }
        assertNull(drive.sample(40_000))
    }
}
