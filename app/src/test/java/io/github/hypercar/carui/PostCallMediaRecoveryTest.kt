package io.github.hypercar.carui

import org.junit.Assert.assertEquals
import org.junit.Test

class PostCallMediaRecoveryTest {
    private val gate = PostCallMediaRecovery()
    private val player = PostCallMediaRecovery.Player("music", 1, 2)
    private var time = 0L
    private var phoneEpoch = Any()

    private fun sample(phone: PostCallMediaRecovery.Phone, music: PostCallMediaRecovery.Player? = player,
        signal: Boolean = false, frames: Int = 12_000): Boolean {
        time += 250
        return gate.observe(time, phone, music, frames, signal, phoneEpoch)
    }

    private fun call() {
        sample(PostCallMediaRecovery.Phone.IDLE, signal = true)
        sample(PostCallMediaRecovery.Phone.OTHER, music = null)
        sample(PostCallMediaRecovery.Phone.IN_CALL, music = null)
        sample(PostCallMediaRecovery.Phone.IN_CALL, music = null)
        sample(PostCallMediaRecovery.Phone.IDLE, music = null)
    }

    @Test fun prolongedSilenceAfterEachCallRequestsOnlyOneRebuild() {
        repeat(2) {
            call()
            assertEquals(0, (1..13).count { sample(PostCallMediaRecovery.Phone.IDLE) })
            assertEquals(true, sample(PostCallMediaRecovery.Phone.IDLE))
            assertEquals(0, (1..34).count { sample(PostCallMediaRecovery.Phone.IDLE) })
        }
    }

    @Test fun elapsedTimeAloneCannotTriggerRecoveryWhenThePcmSamplesAreInsufficient() {
        call()
        assertEquals(0, (1..24).count { sample(PostCallMediaRecovery.Phone.IDLE, frames = 2_000) })
        assertEquals(0, (1..6).count { sample(PostCallMediaRecovery.Phone.IDLE) })
        assertEquals(true, sample(PostCallMediaRecovery.Phone.IDLE))
    }

    @Test fun noRecoveryForOrdinarySilenceOrWhilePhoneStateIsUnknown() {
        assertEquals(0, (1..48).count { sample(PostCallMediaRecovery.Phone.IDLE) })
        call()
        assertEquals(0, (1..40).count { sample(PostCallMediaRecovery.Phone.OTHER) })
    }

    @Test fun pauseMuteSignalAndMissingPcmEachBreakTheSilenceWindow() {
        call()
        repeat(3) { step ->
            assertEquals(0, (1..8).count { sample(PostCallMediaRecovery.Phone.IDLE) })
            val triggered = when (step) {
                0 -> sample(PostCallMediaRecovery.Phone.IDLE, music = null)
                1 -> sample(PostCallMediaRecovery.Phone.IDLE, signal = true)
                else -> sample(PostCallMediaRecovery.Phone.IDLE, frames = 0)
            }
            assertEquals(false, triggered)
        }
        assertEquals(1, (1..24).count { sample(PostCallMediaRecovery.Phone.IDLE) })
    }

    @Test fun previousCallCannotCarryEvidenceAcrossNewCallOrTrackAndRecoveryExpires() {
        call()
        assertEquals(0, (1..11).count { sample(PostCallMediaRecovery.Phone.IDLE) })
        assertEquals(false, sample(PostCallMediaRecovery.Phone.IDLE, music = player.copy(track = 3)))
        sample(PostCallMediaRecovery.Phone.IN_CALL, music = null)
        assertEquals(0, (1..20).count { sample(PostCallMediaRecovery.Phone.IN_CALL) })
        assertEquals(0, (1..140).count { sample(PostCallMediaRecovery.Phone.IDLE, music = null) })
        assertEquals(0, (1..24).count { sample(PostCallMediaRecovery.Phone.IDLE) })
    }

    @Test fun initiallySilentMediaDoesNotArmRecovery() {
        sample(PostCallMediaRecovery.Phone.IDLE)
        sample(PostCallMediaRecovery.Phone.IN_CALL, music = null)
        assertEquals(0, (1..40).count { sample(PostCallMediaRecovery.Phone.IDLE) })
    }

    @Test fun twoSecondsOfRecoveredMediaDisarmTheWatchButABriefTailDoesNot() {
        call()
        repeat(12) { sample(PostCallMediaRecovery.Phone.IDLE, signal = true) }
        assertEquals(0, (1..24).count { sample(PostCallMediaRecovery.Phone.IDLE) })

        call()
        repeat(5) { sample(PostCallMediaRecovery.Phone.IDLE, signal = true) }
        assertEquals(1, (1..24).count { sample(PostCallMediaRecovery.Phone.IDLE) })
    }

    @Test fun aCallBetweenPollsCancelsTheOldWindow() {
        call()
        assertEquals(0, (1..11).count { sample(PostCallMediaRecovery.Phone.IDLE) })
        phoneEpoch = Any()
        assertEquals(0, (1..42).count { sample(PostCallMediaRecovery.Phone.IDLE) })
    }

    @Test fun pauseAndResumeBetweenPollsRequireAnotherFullWindow() {
        call()
        assertEquals(0, (1..11).count { sample(PostCallMediaRecovery.Phone.IDLE) })
        val resumed = player.copy(playbackRun = 1)
        assertEquals(0, (1..10).count { sample(PostCallMediaRecovery.Phone.IDLE, resumed) })
        assertEquals(true, sample(PostCallMediaRecovery.Phone.IDLE, resumed))
    }

    @Test fun queuedTicketExpiresAndRejectsChangedCallTrackPlaybackOrCapture() {
        val scope = PostCallMediaRecovery.Scope(4, phoneEpoch, player, 12)
        val ticket = PostCallMediaRecovery.Ticket(scope, 10_000)
        assertEquals(true, ticket.allows(10_500, scope))
        assertEquals(false, ticket.allows(11_501, scope))
        val expiredScopes = listOf(scope.copy(capture = 5), scope.copy(call = Any()), scope.copy(player = null),
            scope.copy(player = player.copy(track = 3)), scope.copy(player = player.copy(playbackRun = 2)),
            scope.copy(signal = 13))
        expiredScopes.forEach { assertEquals(false, ticket.allows(10_500, it)) }
    }
}
