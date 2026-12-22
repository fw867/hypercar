package io.github.hypercar.navigation

import io.github.hypercar.carui.ReceiverUiStore
import org.junit.Assert.*
import org.junit.Test

class AmapAutoAppearanceTest {
    private val ui = ReceiverUiStore()
    private val sent = mutableListOf<Int>()
    private var current = true
    private var queries = 0
    private fun link() = AmapAutoAppearance(ui.state.value.session, { current }, { sent.add(it) }, { queries++ })
    private val link = link()

    @Test fun startupAndChangesUseMapThenUiThenLegacyAndNeverGuess() {
        link.sync(ui.state.value)
        link.receive(ui.state.value, 10016, 0, null)
        assertTrue(sent.isEmpty())
        ui.setLegacyNight(true)
        link.sync(ui.state.value)
        link.sync(ui.state.value)
        ui.handle("uiAppearanceUpdate", """{"night":false}""")
        link.sync(ui.state.value)
        ui.handle("mapAppearanceUpdate", """{"night":true}""")
        link.sync(ui.state.value)
        ui.setLegacyNight(false)
        link.sync(ui.state.value)
        ui.handle("mapAppearanceUpdate", """{"night":false}""")
        link.sync(ui.state.value)
        assertEquals(listOf(0, 1, 0, 1), sent)
        assertEquals(5, queries)
    }

    @Test fun queriesAndColdStartResendButDriveRestrictionsAndModeReportsDoNotEcho() {
        ui.setLegacyNight(false)
        link.sync(ui.state.value)
        for (status in listOf(37, 38, 8)) link.receive(ui.state.value, 10019, null, status)
        link.receive(ui.state.value, 10016, 1, null)
        link.receive(ui.state.value, 10016, 99, null)
        link.receive(ui.state.value, 10001, 0, null)
        assertEquals(listOf(1), sent)
        link.receive(ui.state.value, 10019, null, 1)
        link.receive(ui.state.value, 10016, 0, null)
        link.receive(ui.state.value, 60020, null, null)
        link.sync(ui.state.value)
        assertEquals(listOf(1, 1, 1, 1), sent)
        assertEquals(1, queries)
    }

    @Test fun stoppedDisplayAndPreviousConnectionCannotReplyOrSuppressNextStartup() {
        ui.setLegacyNight(true)
        link.sync(ui.state.value)
        current = false
        ui.setLegacyNight(false)
        link.sync(ui.state.value)
        link.receive(ui.state.value, 10016, 0, null)
        ui.reset()
        current = true
        ui.setLegacyNight(true)
        link.receive(ui.state.value, 60020, null, null)
        link.sync(ui.state.value)
        assertEquals(listOf(0), sent)
        link().sync(ui.state.value)
        assertEquals(listOf(0, 0), sent)
        assertEquals(2, queries)
    }

    @Test fun unknownVehicleModeIsReadOnlyAndQueriedOnceUntilFirstSignal() {
        repeat(3) { link.sync(ui.state.value) }
        link.receive(ui.state.value, 10019, null, 38)
        link.receive(ui.state.value, 60020, null, null)
        assertEquals(1, queries)
        assertTrue(sent.isEmpty())
        ui.setLegacyNight(false)
        link.sync(ui.state.value)
        assertEquals(listOf(1), sent)
        assertEquals(2, queries)
    }

    @Test fun aFailedSendCanBeRetriedOnTheNextSync() {
        var attempts = 0
        val appearance = AmapAutoAppearance(0, { true }, { ++attempts > 1 }, { queries++ })
        ui.setLegacyNight(true)
        repeat(3) { appearance.sync(ui.state.value) }
        assertEquals(2, attempts)
        assertEquals(1, queries)
    }
}
