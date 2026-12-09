package io.github.hypercar.net

import org.junit.Assert.*
import org.junit.Test

class SpecifierJoinFailureTest {
    @Test fun earlyRefusalDoesNotInventForegroundOrPasswordCause() {
        val message = SpecifierJoinFailure.describe(120, 60_000, true, true)
        assertTrue(message.contains("不能仅凭此回调判定原因"))
        assertFalse(message.contains("超时"))
    }
    @Test fun timeoutIsRecognizedWithAndWithoutTheLastSystemCallback() {
        for ((deadline, callback) in listOf(30_000L to true, 60_000L to true, 60_000L to false)) {
            val elapsed = deadline + 12
            val message = SpecifierJoinFailure.describe(elapsed, deadline, callback, true)
            assertTrue(message.contains("超时"))
            assertTrue(message.contains("${elapsed}ms"))
        }
    }
    @Test fun disabledWifiHasAnActionableCauseEvenAtDeadline() {
        val message = SpecifierJoinFailure.describe(60_001, 60_000, true, false)
        assertTrue(message.contains("Wi-Fi 开关已关闭"))
        assertFalse(message.contains("超时"))
    }
}
