package io.github.hypercar.session

import org.junit.Assert.*
import org.junit.Test

class HonorCarLifeShortcutTest {
    @Test fun opensTheHonorManagerWithTheCarLifeAction() {
        assertEquals("com.hihonor.auto", honorCarLifePage.packageName)
        assertEquals("com.hihonor.auto.settings.ManagerActivity", honorCarLifePage.activityName)
        assertEquals("com.hihonor.auto.action.CAR_LIFE_MANAGER_VIEW", honorCarLifePage.action)
        assertNull(honorCarLifePage.uri)
    }
}
