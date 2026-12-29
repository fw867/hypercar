package io.github.hypercar.session

import android.content.Intent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SilentLaunchPolicyTest {
    @Test fun armsOnlyForFreshMainLaunchWhenSilentModeIsEnabled() {
        assertTrue(
            SilentLaunchPolicy.shouldArmOnCreate(
                hasSavedInstanceState = false,
                intentAction = Intent.ACTION_MAIN,
                silentLaunchEnabled = true,
            )
        )
        assertFalse(
            SilentLaunchPolicy.shouldArmOnCreate(
                hasSavedInstanceState = true,
                intentAction = Intent.ACTION_MAIN,
                silentLaunchEnabled = true,
            )
        )
        assertFalse(
            SilentLaunchPolicy.shouldArmOnCreate(
                hasSavedInstanceState = false,
                intentAction = Intent.ACTION_MAIN,
                silentLaunchEnabled = false,
            )
        )
        assertFalse(
            SilentLaunchPolicy.shouldArmOnCreate(
                hasSavedInstanceState = false,
                intentAction = "io.github.hypercar.SHOW_PROJECTION",
                silentLaunchEnabled = true,
            )
        )
    }

    @Test fun armsOnNewMainIntentOnlyWhenSilentModeIsEnabled() {
        assertTrue(SilentLaunchPolicy.shouldArmOnNewIntent(Intent.ACTION_MAIN, silentLaunchEnabled = true))
        assertFalse(SilentLaunchPolicy.shouldArmOnNewIntent(Intent.ACTION_MAIN, silentLaunchEnabled = false))
        assertFalse(SilentLaunchPolicy.shouldArmOnNewIntent(Intent.ACTION_VIEW, silentLaunchEnabled = true))
        assertFalse(SilentLaunchPolicy.shouldArmOnNewIntent(null, silentLaunchEnabled = true))
    }

    @Test fun suppressesSystemDiscoverabilityPromptWhenSilentModeIsEnabled() {
        assertFalse(SilentLaunchPolicy.allowsSystemDiscoverabilityPrompt(silentLaunchEnabled = true))
        assertTrue(SilentLaunchPolicy.allowsSystemDiscoverabilityPrompt(silentLaunchEnabled = false))
    }

    @Test fun waitsForInitialPermissionsAndManualReadinessBeforeConnecting() {
        assertEquals(
            SilentLaunchAction.WAIT,
            SilentLaunchPolicy.evaluate(
                pending = false,
                initialPermissionsDone = true,
                showingBrowser = false,
                showingYadea = false,
                projectionBusy = false,
                onHomeTab = true,
                manualReady = true,
                hasSelectedProfile = true,
            )
        )
        assertEquals(
            SilentLaunchAction.WAIT,
            SilentLaunchPolicy.evaluate(
                pending = true,
                initialPermissionsDone = false,
                showingBrowser = false,
                showingYadea = false,
                projectionBusy = false,
                onHomeTab = true,
                manualReady = true,
                hasSelectedProfile = true,
            )
        )
        assertEquals(
            SilentLaunchAction.WAIT,
            SilentLaunchPolicy.evaluate(
                pending = true,
                initialPermissionsDone = true,
                showingBrowser = false,
                showingYadea = false,
                projectionBusy = false,
                onHomeTab = true,
                manualReady = false,
                hasSelectedProfile = true,
            )
        )
        assertEquals(
            SilentLaunchAction.CONNECT,
            SilentLaunchPolicy.evaluate(
                pending = true,
                initialPermissionsDone = true,
                showingBrowser = false,
                showingYadea = false,
                projectionBusy = false,
                onHomeTab = true,
                manualReady = true,
                hasSelectedProfile = true,
            )
        )
    }

    @Test fun consumesWithoutConnectingWhenSessionIsBusyOrTargetIsNonCarPlayOrProfileMissing() {
        assertEquals(
            SilentLaunchAction.CONSUME_ONLY,
            SilentLaunchPolicy.evaluate(
                pending = true,
                initialPermissionsDone = true,
                showingBrowser = true,
                showingYadea = false,
                projectionBusy = false,
                onHomeTab = true,
                manualReady = true,
                hasSelectedProfile = true,
            )
        )
        assertEquals(
            SilentLaunchAction.CONSUME_ONLY,
            SilentLaunchPolicy.evaluate(
                pending = true,
                initialPermissionsDone = true,
                showingBrowser = false,
                showingYadea = true,
                projectionBusy = false,
                onHomeTab = true,
                manualReady = true,
                hasSelectedProfile = true,
            )
        )
        assertEquals(
            SilentLaunchAction.CONSUME_ONLY,
            SilentLaunchPolicy.evaluate(
                pending = true,
                initialPermissionsDone = true,
                showingBrowser = false,
                showingYadea = false,
                projectionBusy = true,
                onHomeTab = true,
                manualReady = true,
                hasSelectedProfile = true,
            )
        )
        assertEquals(
            SilentLaunchAction.CONSUME_ONLY,
            SilentLaunchPolicy.evaluate(
                pending = true,
                initialPermissionsDone = true,
                showingBrowser = false,
                showingYadea = false,
                projectionBusy = false,
                onHomeTab = false,
                manualReady = true,
                hasSelectedProfile = true,
            )
        )
        assertEquals(
            SilentLaunchAction.CONSUME_ONLY,
            SilentLaunchPolicy.evaluate(
                pending = true,
                initialPermissionsDone = true,
                showingBrowser = false,
                showingYadea = false,
                projectionBusy = false,
                onHomeTab = true,
                manualReady = true,
                hasSelectedProfile = false,
            )
        )
    }
}
