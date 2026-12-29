package io.github.hypercar.spike

import org.junit.Assert.*
import org.junit.Test

class BmwCallOutputTest {
    @Test fun needsContinuousDuplexAndStopsOnGap() {
        val policy = BmwCallOutput()
        for (t in 0L..2000L step 20) assertNull(policy.microphone(t))
        for (t in 3000L..3100L step 20) {
            policy.down(t)
            assertNull(policy.microphone(t))
        }
        policy.down(3120)
        assertEquals(3720L, policy.microphone(3120))
        assertNull(policy.microphone(3140))
        assertEquals(3760L, policy.microphone(3160))
        assertNull(policy.microphone(3400))
        policy.down(6000)
        assertNull(policy.microphone(6000))
    }
}
