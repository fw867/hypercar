package io.github.hypercar.core

import io.github.hypercar.settings.HardwareVideoSupport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test

class TranscodeComponentTest {
    @Test fun composedVideoUsesTheVisibleDecoderCropAndPreservesTheBottomBar() {
        val safe = TranscodeRect(10, 4, 2860, 836)
        val decoded = requireNotNull(TranscodeRect.decoderCrop(2560, 900, 0, 52, 2559, 799))
        assertEquals(TranscodeRect(0, 52, 2560, 748), decoded)
        assertEquals(TranscodeRect(10, 4, 2860, 835), safe.fit(decoded.width, decoded.height))
        assertEquals(safe, safe.forSource(decoded, fill = true))
        assertEquals(TranscodeRect(251, 4, 2377, 836),
            safe.forSource(TranscodeRect(0, 0, 2560, 900), fill = false))
        assertNull(TranscodeRect.decoderCrop(2560, 900, 0, null, 2560, 899))
    }

    @Test fun prefersRealtimeOverThePlatformOrderForBothSidesOfTranscode() {
        val components = linkedMapOf(
            "earlier unguaranteed" to HardwareVideoSupport.UNGUARANTEED,
            "earlier unknown" to HardwareVideoSupport.UNKNOWN,
            "first realtime" to HardwareVideoSupport.GUARANTEED,
            "second realtime" to HardwareVideoSupport.GUARANTEED,
        )
        assertEquals(listOf("first realtime", "second realtime", "earlier unknown", "earlier unguaranteed"),
            rankTranscodeComponents(components.keys.asSequence(), components::getValue))
    }

    @Test fun preservesStructurallyCompatibleFallbackButNeverSelectsAnInvalidFormat() {
        val components = linkedMapOf(
            "invalid format" to HardwareVideoSupport.UNSUPPORTED,
            "compatible without a guarantee" to HardwareVideoSupport.UNGUARANTEED,
        )
        assertEquals(listOf("compatible without a guarantee"), rankTranscodeComponents(components.keys.asSequence(), components::getValue))
        assertEquals(emptyList<String>(), rankTranscodeComponents(sequenceOf("invalid format"), components::getValue))
    }

    @Test fun fallsBackToTheNextEncoderAndDecoderWithoutReopeningAWorkingEncoder() {
        val attempts = mutableListOf<String>()
        val selected = startTranscodeComponents(
            listOf("hardware 1", "hardware 2"), listOf("decoder 1", "decoder 2"),
            isOpen = { true },
            startEncoder = { name ->
                attempts += name
                if (name == "hardware 1") throw TranscodeHardwareUnavailable("unsupported configuration")
            },
            startDecoder = { name ->
                attempts += name
                if (name == "decoder 1") throw TranscodeHardwareUnavailable("unsupported configuration")
            },
            resetEncoder = { attempts += "close encoder" }, resetDecoder = { attempts += "close decoder" },
        )
        assertEquals("hardware 2" to "decoder 2", selected)
        assertEquals(listOf("hardware 1", "close encoder", "hardware 2", "decoder 1", "close decoder", "decoder 2"), attempts)
    }

    @Test fun reportsUnavailableOnlyWhenAllPermittedPairsAreExhaustedWithoutATemporaryFailure() {
        fun start(firstFailure: Exception, secondFailure: Exception) = startTranscodeComponents(listOf(1), listOf(2, 3),
            isOpen = { true }, startEncoder = { },
            startDecoder = { throw if (it == 2) firstFailure else secondFailure }, resetEncoder = { }, resetDecoder = { })
        val rejected = TranscodeHardwareUnavailable("unsupported configuration")
        assertSame(rejected, assertThrows(TranscodeHardwareUnavailable::class.java) { start(rejected, rejected) })
        val temporary = IllegalStateException("hardware currently in use")
        assertSame(temporary, assertThrows(IllegalStateException::class.java) { start(temporary, rejected) })
    }

    @Test fun closeDuringInitializationPreventsOpeningAnotherCandidate() {
        var open = true
        val attempts = mutableListOf<Int>()
        assertNull(startTranscodeComponents(listOf(1, 2), listOf(3), isOpen = { open },
            startEncoder = { name ->
                attempts += name
                open = false
                throw TranscodeHardwareUnavailable("interrupted startup")
            }, startDecoder = { attempts += it }, resetEncoder = { }, resetDecoder = { }))
        assertEquals(listOf(1), attempts)
    }
}
