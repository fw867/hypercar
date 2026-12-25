package io.github.hypercar.navigation

import io.github.hypercar.carui.CarThemeMode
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

    @Test fun queriesAndColdStartResendAndMismatchHealsOnceWithoutEchoingMatchingMode() {
        ui.setLegacyNight(false)
        link.sync(ui.state.value)
        // Matching mode report (37=day) and unrelated status (8) do not echo.
        for (status in listOf(37, 8)) link.receive(ui.state.value, 10019, null, status)
        link.receive(ui.state.value, 10016, 1, null)
        link.receive(ui.state.value, 10016, 99, null)
        link.receive(ui.state.value, 10001, 0, null)
        assertEquals(listOf(1), sent)
        // A mismatched mode report (38=night when car is day) resends once, then stops looping.
        link.receive(ui.state.value, 10019, null, 38)
        link.receive(ui.state.value, 10019, null, 38)
        assertEquals(listOf(1, 1), sent)
        // Once Auto reports matching day (37), a later mismatch (38) can heal again.
        link.receive(ui.state.value, 10019, null, 37)
        link.receive(ui.state.value, 10019, null, 38)
        assertEquals(listOf(1, 1, 1), sent)
        link.receive(ui.state.value, 10019, null, 1)
        link.receive(ui.state.value, 10016, 0, null)
        link.receive(ui.state.value, 60020, null, null)
        link.sync(ui.state.value)
        assertEquals(listOf(1, 1, 1, 1, 1, 1), sent)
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

    @Test fun followsCarThemeModeAndFallsBackToSystemDayNightWhenReceiverOmitsAppearance() {
        // Receiver has no appearance signal: AUTO falls back to system day (false -> lamp 1).
        link.sync(ui.state.value, CarThemeMode.AUTO, systemNight = false)
        assertEquals(listOf(1), sent)
        // Explicit DARK / LIGHT in Car UI overrides both system and receiver mode.
        link.sync(ui.state.value, CarThemeMode.DARK, systemNight = false)
        link.sync(ui.state.value, CarThemeMode.LIGHT, systemNight = true)
        assertEquals(listOf(1, 0, 1), sent)
        // Back to AUTO: receiver signal takes priority over system day/night.
        ui.setLegacyNight(true)
        link.sync(ui.state.value, CarThemeMode.AUTO, systemNight = false)
        assertEquals(listOf(1, 0, 1, 0), sent)
    }

    @Test fun explicitThemeAndAutoMismatchSend10048DayNightMode() {
        val modes = mutableListOf<Int>()
        val appearance = AmapAutoAppearance(ui.state.value.session, { current }, { sent.add(it) }, { queries++ }, { modes.add(it) })
        // AUTO mode starts with 10017 lamp only.
        appearance.sync(ui.state.value, CarThemeMode.AUTO, systemNight = false)
        assertEquals(listOf(1), sent)
        assertTrue(modes.isEmpty())
        // Auto ignores 10017 at night and replies 10019 night=true (38) -> heal once with 10048 day (1).
        appearance.receive(ui.state.value, 10019, null, 38, CarThemeMode.AUTO, systemNight = false)
        appearance.receive(ui.state.value, 10019, null, 38, CarThemeMode.AUTO, systemNight = false)
        assertEquals(listOf(1), modes)
        // Explicit DARK / LIGHT immediately dispatches 10048 night (2) / day (1).
        appearance.sync(ui.state.value, CarThemeMode.DARK, systemNight = false)
        appearance.sync(ui.state.value, CarThemeMode.LIGHT, systemNight = true)
        assertEquals(listOf(1, 2, 1), modes)
    }

    @Test fun mismatchRetriesFailedLampAndModeThenSuppressesEchoes() {
        var lamps = 0
        var modes = 0
        val appearance = AmapAutoAppearance(ui.state.value.session, { true }, { ++lamps != 2 }, {}, { ++modes != 1 })
        ui.setLegacyNight(true)
        appearance.sync(ui.state.value)
        repeat(5) { appearance.receive(ui.state.value, 10019, null, 37) }
        assertEquals(4, lamps) // initial, failed lamp, failed mode, success
        assertEquals(2, modes)
    }

    @Test fun sameColourAutoIntervalRearmsExplicitModeOnce() {
        for ((theme, mode) in listOf(CarThemeMode.LIGHT to 1, CarThemeMode.DARK to 2)) {
            val modes = mutableListOf<Int>()
            val appearance = AmapAutoAppearance(ui.state.value.session, { true }, { true }, {}, { modes.add(it) })
            val night = theme == CarThemeMode.DARK
            appearance.sync(ui.state.value, theme, night)
            appearance.sync(ui.state.value, CarThemeMode.AUTO, night)
            assertEquals(listOf(mode), modes)
            repeat(2) { appearance.sync(ui.state.value, theme, night) }
            assertEquals(listOf(mode, mode), modes)
        }
    }

    @Test fun switchingFromAutoDayToExplicitLightStillSends10048DayMode() {
        val modes = mutableListOf<Int>()
        val appearance = AmapAutoAppearance(ui.state.value.session, { current }, { sent.add(it) }, { queries++ }, { modes.add(it) })
        // AUTO resolves to day (night=false): sends 10017 lamp=1 only, no 10048 yet.
        appearance.sync(ui.state.value, CarThemeMode.AUTO, systemNight = false)
        assertEquals(listOf(1), sent)
        assertTrue(modes.isEmpty())
        // User explicitly selects LIGHT: night stays false, but 10048 day (1) must still be dispatched.
        appearance.sync(ui.state.value, CarThemeMode.LIGHT, systemNight = false)
        assertEquals(listOf(1), modes)
        // Repeating LIGHT is idempotent.
        appearance.sync(ui.state.value, CarThemeMode.LIGHT, systemNight = false)
        assertEquals(listOf(1), modes)
        // Switching AUTO to night (night=true) then explicit DARK still sends 10048 night (2).
        ui.setLegacyNight(true)
        appearance.sync(ui.state.value, CarThemeMode.AUTO, systemNight = false)
        assertEquals(listOf(1), modes)
        appearance.sync(ui.state.value, CarThemeMode.DARK, systemNight = false)
        assertEquals(listOf(1, 2), modes)
    }
}
