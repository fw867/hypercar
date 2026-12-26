package io.github.hypercar.navigation

import io.github.hypercar.carui.BaiduMapAccess
import io.github.hypercar.carui.CarThemeMode
import io.github.hypercar.carui.MapProvider
import io.github.hypercar.carui.ReceiverUiStore
import io.github.hypercar.shizuku.ShellMutation
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class UcarMapAppearanceTest {
    private val ui = ReceiverUiStore()
    private val writes = mutableListOf<String>()
    private var deletes = 0
    private var current = true
    private var original: String? = "0"
    private var key = Any()
    private var readFailed = false
    private val state = UcarMapAppearanceState()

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
            bindingKey = key,
            readCurrent = { if (readFailed) Result.failure(IllegalStateException()) else Result.success(original) },
            writeValue = { v ->
                if (writeOk) {
                    writes.add(v)
                    original = v
                    ShellMutation.Succeeded
                } else {
                    ShellMutation.NotStarted
                }
            },
        )
    }

    private fun restore() = runBlocking {
        state.restore({ current }, { Result.success(original) }) { v ->
            if (v == null) deletes++ else writes.add(v)
            original = v
            ShellMutation.Succeeded
        }
    }

    @Test fun baiduNeedsTheCurrentConfirmedNativeTaskEvenWhenAnOldReadFinishesLate() = runTest {
        val access = BaiduMapAccess { current }
        fun allowed() = MapProvider.BAIDU.acceptsUcarNight(true, access)
        assertFalse(allowed())
        access.confirm()
        assertTrue(allowed())
        assertFalse(MapProvider.BAIDU.acceptsUcarNight(false, access))
        assertFalse(MapProvider.BAIDU.acceptsUcarNight(true, null))
        assertFalse(MapProvider.AMAP.acceptsUcarNight(true, access))
        assertTrue(MapProvider.AMAP.acceptsUcarNight(true, null))
        assertFalse(MapProvider.AMAP.acceptsUcarNight(false, null))
        for (other in MapProvider.entries.filterNot { it.usesCarInterface }) {
            assertFalse(other.acceptsUcarNight(true, null))
            assertFalse(other.acceptsUcarNight(true, access))
        }
        ui.setLegacyNight(true)
        val receiver = ui.state.value
        assertFalse(state.sync(receiver.session, receiver, current = ::allowed, bindingKey = access,
            readCurrent = { current = false; Result.success("0") },
            writeValue = { error("retired Baidu display") }))
        assertFalse(allowed())
        assertFalse(state.pendingRestore)
    }

    @Test fun baiduLayoutHandoffAndNewReceiverKeepOneBackupWithoutReplayingOldNight() = runTest {
        original = "2"
        ui.handle("mapAppearanceUpdate", """{"night":true}""")
        val previous = ui.state.value.session
        var attached: BaiduMapAccess? = null
        fun attach(): BaiduMapAccess {
            lateinit var access: BaiduMapAccess
            access = BaiduMapAccess { attached === access }
            attached = access
            access.confirm()
            return access
        }
        suspend fun send(access: BaiduMapAccess, session: Long = ui.state.value.session) =
            state.sync(session, ui.state.value, current = { MapProvider.BAIDU.acceptsUcarNight(true, access) },
                bindingKey = access, readCurrent = { Result.success(original) },
                writeValue = { writes.add(it); original = it; ShellMutation.Succeeded })
        val card = attach()
        assertTrue(send(card))
        val fullscreen = attach()
        assertFalse(send(fullscreen))
        ui.reset()
        ui.setLegacyNight(false)
        val reconnected = attach()
        assertFalse(send(card))
        assertFalse(send(fullscreen))
        assertFalse(send(reconnected, previous))
        assertTrue(send(reconnected))
        assertTrue(restore())
        assertEquals(listOf("1", "0", "2"), writes)
    }

    @Test fun failedOrMalformedReadNeverAuthorizesOverwriteOrDelete() {
        readFailed = true
        assertFalse(sync(CarThemeMode.DARK))
        readFailed = false
        original = "unknown"
        assertFalse(sync(CarThemeMode.DARK))
        assertFalse(restore())
        assertEquals(0, deletes)
        assertTrue(writes.isEmpty())
    }

    @Test fun rebindChecksLiveValueBeforeSameTargetShortcut() {
        original = "2"
        assertTrue(sync(CarThemeMode.DARK))
        key = Any()
        readFailed = true
        assertFalse(sync(CarThemeMode.DARK))
        readFailed = false
        original = "0"
        assertTrue(sync(CarThemeMode.DARK))
        assertTrue(restore())
        assertEquals(listOf("1", "1", "0"), writes)
    }

    @Test fun rebindRetainsOriginalWhenLastWriteStillOwned() {
        original = "2"
        assertTrue(sync(CarThemeMode.DARK))
        key = Any()
        original = "1"
        assertFalse(sync(CarThemeMode.DARK))
        assertTrue(restore())
        assertEquals(listOf("1", "2"), writes)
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

    @Test fun firstRealOverwriteBacksUpChangesSinceNoOp() {
        assertFalse(sync(CarThemeMode.LIGHT))
        original = "2"
        assertTrue(sync(CarThemeMode.DARK))
        assertTrue(restore())
        assertEquals(listOf("1", "2"), writes)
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
            state.restore({ true }, { Result.success(original) }) { ShellMutation.NotStarted }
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
            state.restore({ true }, { Result.success(original) }) { ShellMutation.NotStarted }
        }
        assertFalse(firstAttempt)
        assertTrue(restore())
        assertEquals(1, deletes)
        assertFalse(restore())
    }

    private val grants = MutableStateFlow<Any?>(null)
    private val restoredDisplays = mutableListOf<Int>()
    private var live: Result<String?> = Result.success("1")
    private fun CoroutineScope.retry(execute: suspend (String?, () -> Boolean) -> Boolean) =
        UcarMapRestore(CoroutineScope(coroutineContext + Dispatchers.Unconfined), Mutex(), state,
            grants, { grants.value }, { v, valid ->
                if (execute(v, valid)) ShellMutation.Succeeded else ShellMutation.NotStarted
            }, { live }) { restoredDisplays.add(it) }

    private suspend fun uncertainWrite(theme: CarThemeMode, finished: CompletableDeferred<Unit>) {
        assertFalse(state.sync(ui.state.value.session, ui.state.value, theme, current = { true },
            bindingKey = key, readCurrent = { Result.success(original) },
            writeValue = { ShellMutation.Uncertain(finished) }))
        assertTrue(state.pendingRestore)
    }

    @Test fun lateWriteMustFinishBeforeStopCanReadOrRestore() = runTest {
        original = "2"
        val finished = CompletableDeferred<Unit>()
        uncertainWrite(CarThemeMode.DARK, finished)
        var reads = 0
        launch {
            assertTrue(state.restore({ true }, { reads++; Result.success(original) }) {
                assertEquals("2", it)
                ShellMutation.Succeeded
            })
        }
        runCurrent()
        assertEquals(0, reads)
        original = "1"
        finished.complete(Unit)
        advanceUntilIdle()
        assertEquals(1, reads)
        assertFalse(state.pendingRestore)
    }

    @Test fun uncertainSecondWritePreservesOriginalForBothPossibleOutcomes() {
        for (after in listOf("1", "0")) {
            original = "2"
            assertTrue(sync(CarThemeMode.DARK))
            runBlocking { uncertainWrite(CarThemeMode.LIGHT, CompletableDeferred(Unit)) }
            original = after
            assertTrue(restore())
            assertEquals("2", original)
        }
    }

    @Test fun externalChangeAfterUncertainWriteIsNotRestored() {
        runBlocking { uncertainWrite(CarThemeMode.DARK, CompletableDeferred(Unit)) }
        original = "2"
        assertFalse(restore())
        assertFalse(state.pendingRestore)
        assertTrue(writes.isEmpty())
    }

    @Test fun rebindWaitsForTimedOutDeleteAndBacksUpUnsetValue() = runTest {
        original = null
        assertTrue(sync(CarThemeMode.DARK))
        val finished = CompletableDeferred<Unit>()
        assertFalse(state.restore({ true }, { Result.success(original) }) {
            assertNull(it)
            ShellMutation.Uncertain(finished)
        })
        launch {
            assertTrue(state.sync(ui.state.value.session, ui.state.value, CarThemeMode.LIGHT, current = { true },
                bindingKey = Any(), readCurrent = { assertTrue(finished.isCompleted); Result.success(original) },
                writeValue = { original = it; ShellMutation.Succeeded }))
        }
        runCurrent()
        original = null
        finished.complete(Unit)
        advanceUntilIdle()
        assertTrue(restore())
        assertEquals(1, deletes)
    }

    @Test fun retryOnSameGrantRechecksAfterReadAndWriteFailure() = runTest {
        assertTrue(sync(CarThemeMode.DARK))
        grants.value = Any()
        var reads = 0
        var attempts = 0
        val retry = UcarMapRestore(this, Mutex(), state, grants, { grants.value }, { _, _ ->
            if (++attempts == 1) ShellMutation.NotStarted else ShellMutation.Succeeded
        }, { if (++reads == 1) Result.failure(IllegalStateException()) else live }) { restoredDisplays.add(it) }
        retry.stop(8)
        advanceUntilIdle()
        assertEquals(3, reads)
        assertEquals(2, attempts)
        assertEquals(1300L, testScheduler.currentTime)
        assertEquals(listOf(8), restoredDisplays)
        assertEquals(0, grants.subscriptionCount.value)
    }

    @Test fun retryIsBoundedAndRebindCancelsBackoff() = runTest {
        assertTrue(sync(CarThemeMode.DARK))
        grants.value = Any()
        var attempts = 0
        val retry = UcarMapRestore(this, Mutex(), state, grants, { grants.value }, { _, _ ->
            attempts++; ShellMutation.NotStarted
        }, { live }) { fail() }
        retry.stop(8)
        advanceUntilIdle()
        assertEquals(5, attempts)
        assertEquals(14_300L, testScheduler.currentTime)
        grants.value = Any()
        runCurrent()
        retry.bind()
        advanceUntilIdle()
        assertEquals(6, attempts)
        assertTrue(state.pendingRestore)
        assertEquals(0, grants.subscriptionCount.value)
    }

    @Test fun externalChangeWhileDisconnectedWinsEvenAfterFailedRead() {
        original = "2"
        assertTrue(sync(CarThemeMode.DARK))
        runBlocking {
            val retry = retry { _, _ -> error("external setting must not be overwritten") }
            retry.stop(7)
            live = Result.failure(IllegalStateException())
            grants.value = Any()
            assertTrue(state.pendingRestore)
            live = Result.success("0")
            grants.value = Any()
            assertFalse(state.pendingRestore)
            assertTrue(restoredDisplays.isEmpty())
        }
    }

    @Test fun stoppedBindingRestoresOnGrantAndUnsubscribesAfterSuccess() {
        ui.setLegacyNight(true)
        assertTrue(sync())
        runBlocking {
            val retry = retry { v, _ -> writes.add(requireNotNull(v)) }
            retry.stop(4)
            assertEquals(listOf("1"), writes)
            grants.value = Any()
            grants.value = Any()
            retry.stop(null)
            assertEquals(listOf("1", "0"), writes)
            assertEquals(listOf(4), restoredDisplays)
            assertEquals(0, grants.subscriptionCount.value)
        }
    }

    @Test fun failedDeleteRetriesOnRepeatStopAndReplacementGrantWithoutSpinning() {
        original = null
        ui.setLegacyNight(true)
        assertTrue(sync())
        grants.value = Any()
        runBlocking {
            val retry = retry { v, _ -> assertNull(v); ++deletes == 3 }
            retry.stop(5)
            assertEquals(1, deletes)
            retry.stop(null)
            assertEquals(2, deletes)
            grants.value = Any()
            assertEquals(3, deletes)
            assertEquals(listOf(5), restoredDisplays)
            assertEquals(0, grants.subscriptionCount.value)
        }
    }

    @Test fun newBindingInvalidatesQueuedShellStartAndInheritsOriginalUntilItsOwnStop() {
        ui.setLegacyNight(true)
        assertTrue(sync())
        grants.value = Any()
        runBlocking {
            val gate = CompletableDeferred<Unit>()
            var attempted = false
            val retry = retry { v, current ->
                attempted = true
                gate.await()
                current() && writes.add(requireNotNull(v))
            }
            retry.stop(6)
            assertTrue(attempted)
            retry.bind()
            gate.complete(Unit)
            grants.value = Any()
            assertEquals(listOf("1"), writes)
            assertTrue(state.pendingRestore)
            retry.stop(7)
            assertEquals(listOf("1", "0"), writes)
            assertEquals(listOf(7), restoredDisplays)
        }
    }
}
