package io.github.hypercar.session

import org.junit.Assert.*
import org.junit.Test

class HonorCarLifeShortcutTest {
    @Test fun honorManagerCanMoveToANewActivityWithoutLeavingItsPackage() {
        val tried = mutableListOf<CarLifePageRoute>()
        val opened = HonorCarLifeShortcut.openFirst {
            tried += it
            it.activityName == null && it.packageName == "com.hihonor.auto" &&
                it.action == "com.hihonor.auto.action.CAR_LIFE_MANAGER_VIEW"
        }
        assertEquals(honorCarLifePage, tried.first())
        assertEquals(tried.last(), opened)
        assertEquals(2, tried.size)
        assertNull(HonorCarLifeShortcut.openFirst { false })
    }

    @Test fun opensTheHonorManagerWithTheCarLifeAction() {
        assertEquals("com.hihonor.auto", honorCarLifePage.packageName)
        assertEquals("com.hihonor.auto.settings.ManagerActivity", honorCarLifePage.activityName)
        assertEquals("com.hihonor.auto.action.CAR_LIFE_MANAGER_VIEW", honorCarLifePage.action)
        assertNull(honorCarLifePage.uri)
    }
}
