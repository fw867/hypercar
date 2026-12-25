package io.github.hypercar.navigation

import io.github.hypercar.carui.CarThemeMode
import io.github.hypercar.carui.ReceiverUiStore
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class AmapUcarAppearanceTest {
    private val ui = ReceiverUiStore()
    private val writes = mutableListOf<String>()
    private var deletes = 0
    private var current = true
    private var original: String? = "0"
    private val state = AmapUcarAppearanceState()

    private fun sync(
        theme: CarThemeMode = CarThemeMode.AUTO,
        systemNight: Boolean? = null,
        uiSession: Long = ui.state.value.session,
        writeOk: Boolean = true,
    ) = runBlocking {
        state.sync(
            uiSession = uiSession,
            ui = ui.state.value,
            themeMode = theme,
            systemNight = systemNight,
            current = { current },
            readCurrent = { original },
            writeValue = { v ->
                if (writeOk) {
                    writes.add(v)
                    true
                } else {
                    false
                }
            },
        )
    }

    private fun restore() = runBlocking {
        state.restore(
            writeValue = { v -> writes.add(v); true },
            deleteValue = { deletes++; true },
        )
    }

    @Test fun syncsNightAndDayWithUcarPolarityAndRestoresOriginalOnStop() {
        // Original is "0" (day); receiver night=true writes "1" (night).
        ui.setLegacyNight(true)
        assertTrue(sync())
        assertFalse(sync()) // idempotent
        // Receiver uiNight=false overrides legacyNight and switches to "0".
        ui.handle("uiAppearanceUpdate", """{"night":false}""")
        assertTrue(sync())
        // Receiver mapNight=true overrides uiNight and switches back to "1".
        ui.handle("mapAppearanceUpdate", """{"night":true}""")
        assertTrue(sync())
        assertEquals(listOf("1", "0", "1"), writes)
        // Stop restores original "0".
        assertTrue(restore())
        assertEquals(listOf("1", "0", "1", "0"), writes)
        assertEquals(0, deletes)
        // Second restore is a no-op.
        assertFalse(restore())
    }

    @Test fun skipsWriteAndRestoreWhenOriginalAlreadyMatchesTarget() {
        original = "0"
        ui.setLegacyNight(false)
        assertFalse(sync())
        assertTrue(writes.isEmpty())
        assertFalse(restore())
        assertTrue(writes.isEmpty())
        assertEquals(0, deletes)
    }

    @Test fun skipsRestoreWriteWhenLastAppliedAlreadyEqualsOriginal() {
        original = "0"
        ui.setLegacyNight(true)
        assertTrue(sync())
        ui.setLegacyNight(false)
        assertTrue(sync())
        assertEquals(listOf("1", "0"), writes)
        // Already back at "0", so restore needs no shell write.
        assertFalse(restore())
        assertEquals(listOf("1", "0"), writes)
        assertEquals(0, deletes)
    }

    @Test fun deletesSettingOnRestoreWhenUnsetOriginally() {
        original = null
        ui.setLegacyNight(true)
        assertTrue(sync())
        assertEquals(listOf("1"), writes)
        assertTrue(restore())
        assertEquals(1, deletes)
        assertEquals(listOf("1"), writes)
    }

    @Test fun followsCarThemeModeAndFallsBackToSystemNight() {
        original = "0"
        // No receiver signal: AUTO falls back to systemNight=true -> writes "1".
        assertTrue(sync(CarThemeMode.AUTO, systemNight = true))
        // LIGHT overrides systemNight -> writes "0".
        assertTrue(sync(CarThemeMode.LIGHT, systemNight = true))
        // DARK overrides receiver day -> writes "1".
        ui.setLegacyNight(false)
        assertTrue(sync(CarThemeMode.DARK, systemNight = false))
        // AUTO uses receiver day (false) over systemNight=true -> writes "0".
        assertTrue(sync(CarThemeMode.AUTO, systemNight = true))
        assertEquals(listOf("1", "0", "1", "0"), writes)
    }

    @Test fun failedWriteRetriesAndStaleSessionOrInactiveBindingIsIgnored() {
        original = "0"
        ui.setLegacyNight(true)
        assertFalse(sync(writeOk = false))
        assertTrue(writes.isEmpty())
        // Retries cleanly on next sync.
        assertTrue(sync(writeOk = true))
        assertEquals(listOf("1"), writes)
        // Stale session or inactive binding cannot write.
        ui.setLegacyNight(false)
        current = false
        assertFalse(sync())
        current = true
        assertFalse(sync(uiSession = ui.state.value.session + 1))
        assertEquals(listOf("1"), writes)
    }

    @Test fun failedRestoreRetainsOriginalAndRetriesCleanlyOnNextRestore() {
        original = "0"
        ui.setLegacyNight(true)
        assertTrue(sync())
        assertEquals(listOf("1"), writes)
        // First restore fails (e.g. Shizuku disconnected): original "0" must be preserved.
        val firstAttempt = runBlocking {
            state.restore(writeValue = { false }, deleteValue = { false })
        }
        assertFalse(firstAttempt)
        // Subsequent restore succeeds and restores original "0", then clears state.
        assertTrue(restore())
        assertEquals(listOf("1", "0"), writes)
        assertFalse(restore())
    }

    @Test fun failedDeleteRestoreRetainsUnsetOriginalAndRetriesCleanly() {
        original = null
        ui.setLegacyNight(true)
        assertTrue(sync())
        val firstAttempt = runBlocking {
            state.restore(writeValue = { false }, deleteValue = { false })
        }
        assertFalse(firstAttempt)
        assertTrue(restore())
        assertEquals(1, deletes)
        assertFalse(restore())
    }
}
