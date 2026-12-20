package io.github.hypercar.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CarLifeShortcutHostTest {
    @Test fun installedHostRetainsItsManualEntryWhenNoPageCanOpen() {
        for (packageName in listOf("com.vivo.carlauncher", "com.vivo.car.networking")) {
            assertEquals(CarLifeShortcutHost.Jovi, CarLifeShortcutHost.detect({ false }, { it == packageName }))
        }
        assertEquals(CarLifeShortcutHost.Honor, CarLifeShortcutHost.detect({ false }, { it == "com.hihonor.auto" }))
    }

    @Test fun usablePageTakesPriorityOverAnotherHostsManualEntry() {
        val host = CarLifeShortcutHost.detect(
            canOpen = { it == CarLifeShortcutHost.Honor },
            isInstalled = { it == "com.vivo.carlauncher" },
        )
        assertEquals(CarLifeShortcutHost.Honor, host)
    }

    @Test fun honorEngineWithStandaloneBaiduOnMagicOsKeepsTheSystemGuide() {
        val packages = setOf("com.baidu.carlife", "com.baidu.carlife.honor")
        assertEquals(CarLifeShortcutHost.Honor,
            CarLifeShortcutHost.detect({ false }, packages::contains, "HONOR"))
        assertNull(CarLifeShortcutHost.detect({ false }, { it == "com.baidu.carlife" }, "HONOR"))
        assertNull(CarLifeShortcutHost.detect({ false }, packages::contains, "other"))
    }

    @Test fun standalonePluginsAndOtherVehicleAppsKeepTheGenericPath() {
        val packages = setOf("com.baidu.carlife", "com.baidu.carlife.honor", "com.carwith", "com.oplus.ocar")
        assertNull(CarLifeShortcutHost.detect({ false }, packages::contains))
    }
}
