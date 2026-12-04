package io.github.hypercar.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ConnectedReceiverNameTest {
    @Test fun actualPeerWinsOverAliasForAnotherCar() {
        assertEquals("MBUX", knownReceiverName("aa", "bb", "我的宝马", "AA", "MBUX", "车载蓝牙"))
    }
    @Test fun aliasOnlyAppliesToTheMatchingReceiver() {
        assertEquals("我的奔驰", knownReceiverName("aa", "AA", "我的奔驰", "aa", "MBUX", null))
    }
    @Test fun oldPeerAndBlankNamesFallBackToCurrentProfile() {
        assertNull(knownReceiverName("aa", "bb", "BMW", "bb", "BMW", " "))
        assertNull(knownReceiverName(null, "bb", "旧车", "bb", "旧对端", null))
    }
}
