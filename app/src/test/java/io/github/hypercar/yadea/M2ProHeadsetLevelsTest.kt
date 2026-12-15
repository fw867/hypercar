package io.github.hypercar.yadea

import android.media.AudioDeviceInfo
import android.media.AudioTrack
import java.nio.ByteBuffer
import org.junit.Assert.*
import org.junit.Test

class M2ProHeadsetLevelsTest {
    @Test fun delayedVolumeReadCannotDescribeAReconnectedHeadsetWithTheSameId() {
        val lines = mutableListOf<String>()
        val policy = M2ProHeadset("receiver-name", lines::add)
        fun bind() = policy.bind(policy.select(setOf(17), null, emptySet(), emptySet()))
        val old = bind()
        policy.added(17)
        val current = bind()
        val state = M2ProHeadset.SystemAudio(7, 15, false, true, 0)
        policy.reportSystem(old, 20, state)
        policy.reportSystem(current, 1500, state)
        assertTrue(lines.isEmpty())
        policy.reportSystem(current, 30, state)
        val line = lines.single()
        assertTrue(line.contains("volume=7/15"))
        assertTrue(line.contains("musicActive=true"))
        assertTrue(line.contains("focus=unknown"))
        assertFalse(line.contains("receiver-name"))
    }

    @Test fun reportsALaneAndConfirmedRouteWithoutRetainingDeviceOrApplicationIdentifiers() {
        val lines = mutableListOf<String>()
        val policy = M2ProHeadset("receiver-name", lines::add)
        val levels = M2ProHeadsetLevels()
        val pcm = byteArrayOf(0, -128, 0, 0)
        levels.dequeued(pcm, 10)
        levels.written(ByteBuffer.wrap(pcm).apply { position(4) }, 4)
        policy.reportLevels(false, AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioTrack.PLAYSTATE_PLAYING,
            checkNotNull(levels.sample(20)))
        val line = lines.single()
        assertTrue(line.contains("lane=MEDIA"))
        assertTrue(line.contains("route=A2DP"))
        assertTrue(line.contains("track=playing"))
        assertTrue(line.contains("inputRmsDbfs=-3.0"))
        assertTrue(line.contains("writtenRmsDbfs=-3.0"))
        assertFalse(line.contains("receiver-name"))
    }

    @Test fun retriesAndPartialWritesCountOnlyTheBytesAcceptedByAudioTrack() {
        val levels = M2ProHeadsetLevels()
        val data = byteArrayOf(0, 0x40, 0, 0x40, 0, -128, -1, 0x7f)
        val buffer = ByteBuffer.wrap(data)
        levels.dequeued(data, 100)
        levels.written(buffer, 0)
        assertNull(levels.sample(101))
        buffer.position(4)
        levels.written(buffer, 4)
        levels.written(buffer, 0)
        val first = checkNotNull(levels.sample(120))
        assertEquals(4L, first.input.samples)
        assertEquals(32768, first.input.peak)
        assertEquals(2L, first.written.samples)
        assertEquals(16384, first.written.peak)
        assertEquals(-6.02, first.written.rmsDbfs!!, 0.01)
        assertEquals(4, buffer.position())
        buffer.position(8)
        levels.written(buffer, 4)
        assertNull(levels.sample(5119))
        val second = checkNotNull(levels.sample(5120))
        assertEquals(0L, second.input.samples)
        assertEquals(2L, second.written.samples)
        assertEquals(32768, second.written.peak)
        assertEquals(0.0, second.written.rmsDbfs!!, 0.01)
        assertNull(levels.sample(10120))
    }

    @Test fun releasedTrackDiscardsPendingAudioAndKeepsLoggingBoundedAcrossReconnects() {
        val levels = M2ProHeadsetLevels()
        fun accept(data: ByteArray, at: Long) {
            levels.dequeued(data, at)
            levels.written(ByteBuffer.wrap(data).apply { position(data.size) }, data.size)
        }
        accept(byteArrayOf(0, -128), 0)
        assertNotNull(levels.sample(0))
        accept(byteArrayOf(0, -128), 20)
        levels.reset()
        accept(byteArrayOf(0, 0), 40)
        assertNull(levels.sample(40))
        val fresh = checkNotNull(levels.sample(5000))
        assertEquals(1L, fresh.input.samples)
        assertEquals(1L, fresh.written.samples)
        assertEquals(0, fresh.written.peak)
        assertNull(fresh.written.rmsDbfs)
        assertEquals(4960L, fresh.windowMs)
    }

    @Test fun aBlockedTrackReportsInputWithoutAttributingUnwrittenSamplesToPlayback() {
        val levels = M2ProHeadsetLevels()
        levels.dequeued(byteArrayOf(1, 0, -1, -1), 10)
        assertNull(levels.sample(11))
        val blocked = checkNotNull(levels.sample(5010))
        assertEquals(2L, blocked.input.samples)
        assertEquals(1, blocked.input.peak)
        assertEquals(0L, blocked.written.samples)
        assertNull(blocked.written.rmsDbfs)
    }
}
