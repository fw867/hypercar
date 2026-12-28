package io.github.hypercar.carui

import org.junit.Assert.*
import org.junit.Test

class LockedMapInputTest {
    private val pkg = MapProvider.AMAP.packageName
    private val component = "$pkg/com.autonavi.map.activity.UcarMapActivity"
    private val name = "Window{123 u0 $component}"
    private val lost = """
        mapFrozen=false
        Display: mDisplayId=0 rootTasks=1
          mCurrentFocus=Window{456 u0 phone.app/.Private}
        Display: mDisplayId=428 rootTasks=1
          mCurrentFocus=null
          mIsImeShowing=false
        Display: mDisplayId=431 rootTasks=1
          mCurrentFocus=Window{789 u0 com.luna.music/.Player}
        #INPUT
          FocusedApplications:
            displayId=428, name='ActivityRecord{abdc u0 $component t123}', dispatchingTimeout=5000ms
          FocusedWindows:
            displayId=0, name='456 phone.app/.Private'
          FocusRequests:
            displayId=428, name='123 $component' result='NO_WINDOW'
        imeFrozen=false
        mCurClient=ClientState{displayId=428}
        mCurTokenDisplayId=428
        mShowRequested=false mInputShown=false
        #END
    """.trimIndent()

    private fun read(text: String) = LockedMapInput.parse(428, MapProvider.AMAP, text)
    private val focused = lost.replace("mCurrentFocus=null", "mCurrentFocus=$name")
        .replace("FocusedWindows:", "FocusedWindows:\n    displayId=428, name='123 $component'")
        .replace("NO_WINDOW", "OK")

    @Test fun otherImeClientAndPhoneFocusAreNotMapFailures() {
        val result = read(focused.replace("ClientState{displayId=428}", "ClientState{displayId=431}")
            .replace("mCurTokenDisplayId=428", "mCurTokenDisplayId=431"))
        assertEquals("431", result.route.client)
        assertEquals("431", result.route.token)
        assertEquals("false", result.route.shown)
        assertEquals("map", result.window)
        assertEquals("map", result.dispatcher)
        assertFalse(result.lostFocus)
        assertFalse("Private" in result.summary)
        assertFalse("luna" in result.summary)
        assertFalse(component in result.summary)
    }

    @Test fun evenRepeatedMapFocusLossMustYieldToAPhoneOrPlayerEditor() {
        val first = read(lost)
        for (foreign in listOf(0, 431)) {
            for (text in listOf(
                lost.replace("ClientState{displayId=428}", "ClientState{displayId=$foreign}"),
                lost.replace("mCurTokenDisplayId=428", "mCurTokenDisplayId=$foreign"),
                lost.replace("#END", "mSelectedDisplayId=$foreign\n#END"),
                lost.replace("#END", "mCurDisplayId=$foreign\n#END"),
                lost.replace("#END", "mDisplayIdToShowIme=$foreign\n#END"),
                lost.replace("mDisplayId=$foreign rootTasks=1", "mDisplayId=$foreign rootTasks=1\nmImeInputTarget=Window{abc}"),
            )) {
                val sample = read(text)
                assertFalse(sample.summary, sample.lostFocus)
                assertNull(first.confirmedTask(sample))
                assertNull(sample.confirmedTask(read(text)))
            }
        }
        assertTrue(read(lost.replace("ClientState{displayId=428}", "null")).lostFocus)
        assertFalse(read(lost.replace("mShowRequested=false", "mShowRequested=true")).lostFocus)
        assertFalse(read(lost.replace("mInputShown=false", "mInputShown=unknown")).lostFocus)
        assertFalse(read(lost.replace("mCurClient=", "missing=")).lostFocus)
        assertFalse(read(lost.replace("imeFrozen=false", "imeFrozen=unknown")).lostFocus)
        assertFalse(read(lost.replace("mapFrozen=false", "mapFrozen=unknown")).lostFocus)
    }

    @Test fun idleLockShadeAndNullRequestNeedIndependentMapAndImeProof() {
        val dump = lost.replace("123 $component' result", "<null>' result")
            .replace("mDisplayId=0 rootTasks=1", "mDisplayId=0 rootTasks=1\nmInputMethodTarget=Window{abc u0 NotificationShade}")
        assertEquals(123, read(dump).confirmedTask(read(dump)))
        for (conflict in listOf(
            dump.replace("NotificationShade}", "NotificationShade}\nmIsImeShowing=true"),
            dump.replace("NotificationShade}", "phone.app/.Editor}"),
            dump.replace("mCurTokenDisplayId=428", "mCurTokenDisplayId=0"),
            dump.replace("NO_WINDOW", "NOT_VISIBLE"),
            dump.replace("t123}", "invalid}"),
            dump.replace("mCurrentFocus=null", "mCurrentFocus=$name"),
        )) assertFalse(read(conflict).lostFocus)
    }

    @Test fun binderCheckCannotExtendDeadlineOrReviveRetiredScreen() {
        val deadline = MapFocusDeadline(100)
        var now = 850L
        assertTrue(deadline.permits({ now }) { true })
        assertFalse(deadline.permits({ now }) { now++; true })
        assertFalse(deadline.permits({ now }) { error("expired request") })
        val original = ReceiverUiState(session = 2, screenOwned = true, mediaVisibilityRevision = 10)
        assertTrue(original.permitsMapFocus(original))
        assertFalse(original.permitsMapFocus(original.copy(session = 3)))
        assertFalse(original.permitsMapFocus(original.copy(mediaVisibilityRevision = 12)))
        assertFalse(original.permitsMapFocus(original.copy(screenOwned = false)))
        assertFalse(original.permitsMapFocus(original.copy(limits = UiLimits(true, setOf("softKeyboard")))))
    }

    @Test fun onlyRepeatEvidenceForSameTaskAndProviderCanRecover() {
        val first = read(lost)
        assertTrue(first.lostFocus)
        assertEquals(123, first.confirmedTask(read(lost)))
        assertNull(first.confirmedTask(read(focused)))
        assertNull(first.confirmedTask(read(lost.replace("t123", "t321"))))
        assertNull(first.confirmedTask(read(lost.replace("NO_WINDOW", "NOT_VISIBLE"))))
        assertFalse(LockedMapInput.parse(0, MapProvider.AMAP, lost.replace("428", "0")).lostFocus)
        for (map in MapProvider.entries) {
            val dump = lost.replace(pkg, map.packageName)
            val sample = LockedMapInput.parse(428, map, dump)
            assertTrue(sample.lostFocus)
            if (map != MapProvider.AMAP) {
                assertNull(first.confirmedTask(sample))
                assertFalse(read(dump).lostFocus)
            }
        }
    }

    @Test fun windowManagerAloneCannotProveDispatcherLoss() {
        val wmOnly = lost.replace("mCurrentFocus=null", "mCurrentFocus=$name")
        assertTrue(read(wmOnly).lostFocus)
        assertFalse(read(wmOnly.replace("NO_WINDOW", "OK")).lostFocus)
        assertFalse(read(wmOnly.replace("NO_WINDOW", "UNKNOWN")).lostFocus)
        for (dump in listOf(
            lost.substringBefore("#END"), lost.replace("FocusedWindows:", ""),
            lost.replace("mCurrentFocus=null", "mCurrentFocus=Window{dialog}"),
            lost.replace("123 $component' result", "dialog other.app/.Login' result"),
            lost.replace("displayId=428,", "displayId=4280,"),
            lost.replace("FocusedWindows:", "FocusedWindows:\n  displayId=428, name='other.app/.Login'"),
            lost.replace("mIsImeShowing=false", "mIsImeShowing=true"),
            lost.replace("#INPUT", "mInputShown=true\n#INPUT"),
            lost.replace("mapFrozen=false", "mapFrozen=true"),
            lost.replace("imeFrozen=false", "imeFrozen=true"),
        )) assertFalse(read(dump).lostFocus)
    }

    @Test fun hintRequiresFrozenKeyboardAndMatchingVisibleMapTarget() {
        val frozen = focused.replace("imeFrozen=false", "imeFrozen=true")
            .replace("mIsImeShowing=false", "mIsImeShowing=true\nmImeInputTarget=$name")
        assertTrue(read(frozen).keyboardOnMap)
        assertFalse(read(frozen.replace("mImeInputTarget", "mOther")).keyboardOnMap)
        val unknown = read(frozen.replace("imeFrozen=true", "imeFrozen=unknown"))
        assertNull(unknown.imeFrozen)
        assertFalse(unknown.keyboardOnMap)
    }

    @Test fun nextGestureUnlockAndReconnectRetireProbesAndThrottleEffects() {
        val watch = MapInputWatch()
        val first = watch.begin(3)
        assertTrue(watch.probe(first, 100))
        val next = watch.begin(3)
        assertFalse(watch.recover(first, 200))
        assertFalse(watch.probe(next, 3_099))
        assertTrue(watch.probe(next, 3_100))
        assertTrue(watch.recover(next, 3_500))
        val unlocked = watch.begin(4)
        assertFalse(watch.current(next))
        assertTrue(watch.probe(unlocked, 3_600))
        assertFalse(watch.recover(unlocked, 18_499))
        assertTrue(watch.recover(unlocked, 18_500))
        assertFalse(watch.recover(unlocked, 40_000))
        val other = MapInputWatch()
        assertTrue(other.probe(other.begin(4), 4_000))
    }
}
