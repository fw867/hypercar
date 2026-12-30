package io.github.hypercar.session

import io.github.hypercar.headunit.HeadUnitProfiles
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class KnownWifiWaitCopyTest {
    @Test fun aClosedRfcommSessionDoesNotKeepTheEndpointWaitMarkedActive() {
        fun progress(count: Int, active: Boolean) = KnownWifiWaitCopy.missingEndpointProgress(
            94, "acl", active, KnownWifiWaitCopy.sessionsThisRound(count, 5),
        )
        assertTrue(progress(5, false).contains("等待 iAP2 会话"))
        assertTrue(progress(6, false).contains("当前会话已结束"))
        assertTrue(progress(7, true).contains("会话进行中"))
        for (active in listOf(true, false)) {
            assertTrue(progress(7, active).contains("尚无可用的 0x5703/0x4301"))
        }
    }

    @Test fun firstPairHintOnlyReplacesGenericWaitAndClearsWhenProgressResumes() {
        val waiting = "等待车机开启 CarPlay"
        val hint = KnownWifiWaitCopy.bmwPairingStep(waiting, true)
        assertTrue(hint.contains("连接新设备"))
        assertEquals(waiting, KnownWifiWaitCopy.bmwPairingStep(hint, false))
        for (step in listOf(KnownWifiWaitCopy.HERO, KnownWifiWaitCopy.ENDPOINT_STEP, "正在认证"))
            assertEquals(step, KnownWifiWaitCopy.bmwPairingStep(step, true))
    }

    @Test fun manualMacUnknownIsNotAMismatchAndMatchesClearTheHint() {
        val manual = io.github.hypercar.settings.PhoneMacSource.EXPLICIT
        val unknown = requireNotNull(KnownWifiWaitCopy.identityHint(manual, "unavailable"))
        val mismatch = requireNotNull(KnownWifiWaitCopy.identityHint(manual, "mismatch"))
        assertFalse(unknown.contains("不一致"))
        assertTrue(mismatch.contains("不一致"))
        assertTrue(KnownWifiWaitCopy.isIdentityHint(unknown))
        assertNull(KnownWifiWaitCopy.identityHint(manual, "match"))
        assertNull(KnownWifiWaitCopy.identityHint(io.github.hypercar.settings.PhoneMacSource.HISTORY, "unavailable"))
    }

    @Test fun id6AclAloneDoesNotClaimCarPlayReconnection() {
        val waiting = "车机已回连，等待 CarPlay 邀请"
        val id6 = HeadUnitProfiles.BMW_ID6.id
        assertEquals("等待车机蓝牙 iAP2 协商",
            KnownWifiWaitCopy.wakeStep(id6, false, KnownWifiWaitCopy.sessionsThisRound(3, 3)))
        assertEquals(waiting, KnownWifiWaitCopy.wakeStep(id6, true, 0))
        assertEquals(waiting, KnownWifiWaitCopy.wakeStep(id6, false, 1))
        assertEquals(waiting, KnownWifiWaitCopy.wakeStep(HeadUnitProfiles.BMW_ID85.id, false, 0))
    }

    @Test fun hotspotFailureSurvivesAnotherInvitationWaitAndFinalTimeout() {
        val failure = "当前车机热点没有通往邀请地址的本地路由"
        val expected = "等待车机新邀请：$failure"
        assertEquals(expected, KnownWifiWaitCopy.invitationStep(failure, "等待车机开启 CarPlay"))
        assertEquals(expected, KnownWifiWaitCopy.invitationStep(failure, "等车机 CarPlay（保持 iAP2，不拆链）"))
        assertEquals("同车 Wi-Fi 恢复等待邀请超时：$failure", KnownWifiWaitCopy.invitationTimeout(failure))
        assertEquals("等待车机开启 CarPlay", KnownWifiWaitCopy.invitationStep(null, "等待车机开启 CarPlay"))
    }

    @Test fun waitingForHeadUnitIap2RequiresBoundWifiAClosedWindowAndNoCurrentSession() {
        assertTrue(KnownWifiWaitCopy.awaitingHeadUnitIap2(true, 0, 0, true))
        assertEquals(0, KnownWifiWaitCopy.sessionsThisRound(3, 3))
        assertTrue(KnownWifiWaitCopy.awaitingHeadUnitIap2(
            wifiBound = true,
            sessionStartCount = 3,
            roundBaseline = 3,
            discoverableWindowOver = true,
        ))
        assertEquals(1, KnownWifiWaitCopy.sessionsThisRound(4, 3))
        assertFalse(KnownWifiWaitCopy.awaitingHeadUnitIap2(true, 4, 3, true))
        assertFalse(KnownWifiWaitCopy.awaitingHeadUnitIap2(true, 0, 0, false))
        assertFalse(KnownWifiWaitCopy.awaitingHeadUnitIap2(false, 0, 0, true))
    }

    @Test fun mercedesEndpointWaitDoesNotPrintTheBmwLine() {
        val mercedes = HeadUnitProfiles.MERCEDES_MBUX.id
        assertTrue(KnownWifiWaitCopy.waitsForHeadUnitEndpoint(mercedes))
        val duringWindow = KnownWifiWaitCopy.boundProgress(
            mercedes, waitedSeconds = 15, sessionsThisRound = 0, awaitingHeadUnitIap2 = false)
        val afterWindow = KnownWifiWaitCopy.boundProgress(
            mercedes, waitedSeconds = 30, sessionsThisRound = 0, awaitingHeadUnitIap2 = true)
        val step = KnownWifiWaitCopy.boundNegotiatingStep(mercedes, awaitingHeadUnitIap2 = true)
        for (line in listOf(duringWindow, afterWindow, step, KnownWifiWaitCopy.endpointOpening())) {
            assertFalse(line!!.contains("宝马"))
            assertFalse(line.contains("交棒"))
            assertFalse(line.contains("ctrl 邀请"))
            assertTrue(line.contains("0x4301"))
            assertTrue(line.contains("车机"))
        }
        assertEquals("等待车机这轮 iAP2 的 0x4301", step)
        assertEquals("SESSION: 还在等车机这轮 iAP2 上的 0x4301，已等 15s", duringWindow)
        assertFalse(duringWindow.contains("本轮蓝牙会话"))
    }

    @Test fun bmwKnownWifiWaitStillPrintsTheHandoffLine() {
        val bmw = HeadUnitProfiles.BMW_ID85.id
        assertFalse(KnownWifiWaitCopy.waitsForHeadUnitEndpoint(bmw))
        val duringWindow = KnownWifiWaitCopy.boundProgress(
            bmw, waitedSeconds = 15, sessionsThisRound = 0, awaitingHeadUnitIap2 = false)
        assertTrue(duringWindow.contains("Wi-Fi ctrl 邀请"))
        assertTrue(duringWindow.contains("交棒"))
        assertTrue(duringWindow.contains("本轮蓝牙会话=0"))
        val sessionStarted = KnownWifiWaitCopy.boundProgress(
            bmw, waitedSeconds = 15, sessionsThisRound = 1, awaitingHeadUnitIap2 = false)
        assertTrue(sessionStarted.contains("本轮蓝牙会话=1"))
        val afterWindow = KnownWifiWaitCopy.boundProgress(
            bmw, waitedSeconds = 45, sessionsThisRound = 0, awaitingHeadUnitIap2 = true)
        assertTrue(afterWindow.contains("车机尚未发起 iAP2"))
        assertTrue(afterWindow.contains("已等 45s"))
        assertTrue(afterWindow.contains("本轮蓝牙会话=0"))
        assertFalse(afterWindow.contains("交棒"))
        assertEquals(KnownWifiWaitCopy.HERO, KnownWifiWaitCopy.boundNegotiatingStep(bmw, true))
        assertNull(KnownWifiWaitCopy.boundNegotiatingStep(bmw, false))
    }
}
