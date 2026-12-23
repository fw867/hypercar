package io.github.hypercar.session

import org.junit.Assert.*
import org.junit.Test

class IdleDialerTest {
    @Test fun retiredEngineCannotUseOrCaptureDialerEvenIfPhoneStaysIdle() {
        val gate = EngineCallbackGate()
        var retireDuringCheck = false
        val target = object : io.github.hypercar.core.RustCoreBridge.EventListener {
            override fun onState(state: String, detail: String) {}
            override fun onLog(line: String) {}
            override fun onStats(fps: Int, frames: Long, kbps: Long, audioPlaying: Boolean, ducking: Boolean) {}
            override fun onNightMode(night: Boolean) {}
            override fun prepareCarWithDialer() = java.util.function.BooleanSupplier {
                if (retireDuringCheck) gate.begin()
                true
            }
        }
        val old = EngineEventListener(gate, gate.begin(), target)
        val queued = old.prepareCarWithDialer()!!
        val current = EngineEventListener(gate, gate.begin(), target)
        assertNull(old.prepareCarWithDialer())
        assertFalse(queued.asBoolean)
        val active = current.prepareCarWithDialer()!!
        assertTrue(active.asBoolean)
        retireDuringCheck = true
        assertFalse(active.asBoolean)
    }

    @Test fun busyUnknownAndStaleDialerAreRejected() {
        var epoch = 0
        var idle = false
        fun capture() = prepareIdleDialer({ epoch }, { idle })
        assertNull(capture())
        assertNull(prepareIdleDialer({ epoch }) { throw SecurityException() })
        idle = true
        val guard = capture()!!
        assertTrue(guard.asBoolean)
        idle = false
        assertFalse(guard.asBoolean)
        idle = true
        epoch++
        assertFalse(guard.asBoolean)
        assertTrue(capture()!!.asBoolean)
        assertNull(prepareIdleDialer({ epoch }) { epoch++; true })
    }
}
