package io.github.hypercar.session

import org.junit.Assert.*
import org.junit.Test

class StartupReadinessTest {
    @Test fun coldAclWakeWaitsOnlyForShizukuWithoutAllowingAnUnverifiedSession() {
        val cold = ready.copy(shizukuReady = false)
        assertTrue(cold.waitingOnlyForShizuku)
        assertTrue(cold.canForwardWake)
        assertFalse(cold.automaticReady)
        assertFalse(cold.manualReady)
        for (blocked in listOf(cold.copy(overlayAllowed = false), cold.copy(wifiEnabled = false),
            cold.copy(bluetoothEnabled = false), cold.copy(locationEnabled = false),
            cold.copy(missingPermissions = listOf("permission")))) {
            assertFalse(blocked.canForwardWake)
        }
        assertTrue(ready.canForwardWake)
        assertTrue(cold.copy(source = "system_carlife").automaticReady)
        assertTrue(cold.copy(source = "carwith", carWithInstalled = true).automaticReady)
    }

    @Test fun grantLossAloneRetainsStandbyButNeverAllowsAConnection() {
        val pending = ready.copy(shizukuReady = false)
        for (radio in listOf(true, false)) {
            val snapshot = pending.copy(bluetoothEnabled = radio)
            assertTrue(snapshot.waitingForStandbyGrant)
            assertFalse(snapshot.automaticReady)
            assertFalse(snapshot.manualReady)
            assertEquals(radio, snapshot.canForwardWake)
            assertFalse(snapshot.copy(overlayAllowed = false).waitingForStandbyGrant)
            assertFalse(snapshot.copy(missingPermissions = listOf("nearby")).waitingForStandbyGrant)
            assertFalse(snapshot.copy(wifiEnabled = false).waitingForStandbyGrant)
            assertFalse(snapshot.copy(source = "carwith").waitingForStandbyGrant)
        }
        assertFalse(ready.waitingForStandbyGrant)
    }

    private val ready = StartupReadiness(source = "car_ui", shizukuReady = true, overlayAllowed = true)

    @Test fun firstInstallMustChooseSourceEvenWithPermissionsAndShizuku() {
        assertFalse(ready.copy(source = null).manualReady)
        assertFalse(ready.copy(source = "unknown").automaticReady)
    }

    @Test fun selfUiAlwaysRequiresRunningGrantedShizuku() {
        assertTrue(ready.manualReady)
        assertTrue(ready.automaticReady)
        assertFalse(ready.copy(shizukuReady = false).manualReady)
        assertFalse(ready.copy(shizukuReady = false, carWithInstalled = true).automaticReady)
    }

    @Test fun carWithRequiresItsOwnPackageButNotShizuku() {
        val carWith = ready.copy(source = "carwith", shizukuReady = false, carWithInstalled = true)
        assertTrue(carWith.manualReady)
        assertTrue(carWith.automaticReady)
        assertFalse(carWith.copy(carWithInstalled = false, shizukuReady = true).manualReady)
    }

    @Test fun oppoCarPlusUsesExistingCarWithSelectionWithoutShizuku() {
        val oppo = ready.copy(source = "carwith", shizukuReady = false, carPlusInstalled = true)
        assertTrue(oppo.manualReady)
        assertTrue(oppo.automaticReady)
        assertFalse(oppo.copy(source = "car_ui").manualReady)
        assertEquals("Car+", oppo.carWithSourceProvider?.label)
        assertEquals("com.oplus.ocar/com.oplus.ocar.CarlifeActivity", oppo.carWithSourceProvider?.component)
    }

    @Test fun vivoJoviSharesTheCarWithSelectionButNeedsRootShizukuForItsAdbEntry() {
        val jovi = ready.copy(source = "carwith", shizukuReady = false, joviInstalled = true)
        assertFalse(jovi.manualReady)
        assertTrue(jovi.manualIssues.any { it.contains("Shizuku") })
        // Wireless-debug Shizuku (shell, uid 2000) is Ready but cannot start the privileged ADB entry.
        val shellShizuku = jovi.copy(shizukuReady = true, shizukuRoot = false)
        assertFalse(shellShizuku.manualReady)
        assertEquals(listOf("用 root 启动 Shizuku 并授权 HyperCar（Jovi InCar 需要）"), shellShizuku.manualIssues)
        val rooted = jovi.copy(shizukuReady = true, shizukuRoot = true)
        assertTrue(rooted.manualReady)
        assertTrue(rooted.automaticReady)
        assertEquals("Jovi InCar", jovi.carWithSourceProvider?.label)
        assertEquals("com.baidu.carlife.vivo/com.baidu.carlife.service.CarlifeConnectService",
            jovi.carWithSourceProvider?.component)
        assertTrue(jovi.carWithSourceProvider?.service == true)
        assertTrue(jovi.carWithSourceProvider?.systemEngine == true)
        assertFalse(jovi.copy(joviInstalled = false).manualReady)
        assertEquals("安装并启用系统 CarWith、Car+ 或 Jovi InCar",
            jovi.copy(joviInstalled = false).manualIssues.single())
    }

    @Test fun xiaomiKeepsItsOriginalLabelAndEntryWhenBothProvidersAreEnabled() {
        val xiaomi = ready.copy(source = "carwith", carWithInstalled = true, carPlusInstalled = true, joviInstalled = true)
        assertEquals("CarWith", xiaomi.carWithSourceProvider?.label)
        assertEquals("com.miui.carlink/com.miui.carlink.castfwk.usb.CarlifeAdbActivity",
            xiaomi.carWithSourceProvider?.component)
        assertNull(xiaomi.copy(carWithInstalled = false, carPlusInstalled = false, joviInstalled = false).carWithSourceProvider)
        assertEquals("Jovi InCar",
            xiaomi.copy(carWithInstalled = false, carPlusInstalled = false).carWithSourceProvider?.label)
    }

    @Test fun systemCarLifeDoesNotRequireXiaomiPackageOrShizuku() {
        val system=ready.copy(source="system_carlife",shizukuReady=false,carWithInstalled=false)
        assertTrue(system.manualReady)
        assertTrue(system.automaticReady)
        assertFalse(system.copy(overlayAllowed=false).automaticReady)
        assertFalse(system.copy(wifiEnabled=false).manualReady)
        assertFalse(system.copy(missingPermissions=listOf("附近设备")).manualReady)
    }

    @Test fun requiredPermissionRevocationBlocksBothEntries() {
        for (permission in listOf("附近设备", "通知", "定位")) {
            val blocked = ready.copy(missingPermissions = listOf(permission))
            assertFalse(blocked.manualReady)
            assertFalse(blocked.automaticReady)
            assertTrue(blocked.manualIssues.contains(permission))
        }
    }

    @Test fun radiosAndRequiredLocationServiceMustBeEnabled() {
        assertFalse(ready.copy(bluetoothEnabled = false).manualReady)
        assertFalse(ready.copy(wifiEnabled = false).automaticReady)
        assertFalse(ready.copy(locationEnabled = false).manualReady)
    }

    @Test fun coldStandbyCanWaitForBluetoothButStillChecksOtherRequirements() {
        val radioOff = ready.copy(bluetoothEnabled = false)
        assertTrue(radioOff.automaticStandbyIssues.isEmpty())
        assertFalse(radioOff.automaticReady)
        assertFalse(radioOff.copy(missingPermissions = listOf("附近设备")).automaticStandbyIssues.isEmpty())
        assertFalse(radioOff.copy(wifiEnabled = false).automaticStandbyIssues.isEmpty())
    }

    @Test fun missingOverlayBlocksAutomaticOnly() {
        val foregroundOnly = ready.copy(overlayAllowed = false)
        assertTrue(foregroundOnly.manualReady)
        assertFalse(foregroundOnly.automaticReady)
        assertEquals(1, foregroundOnly.automaticIssues.size)
    }
}
