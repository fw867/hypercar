package io.github.hypercar.bluetooth

import io.github.hypercar.headunit.HeadUnitProfiles
import io.github.hypercar.session.PairingEvidence
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 车机 HFP/A2DP 拦截的准入规则（纯函数，不碰蓝牙栈）。
 *
 * 现场依据：2026-11-01 11:05:10.840 手机自己回连 HFP → 11:05:13.038 车机
 * `Remote Terminated`，iAP2 从未打开；成功那次没有 HFP 先行。
 */
class CarProfileGuardTest {
    @Test fun hondaNeedsBothCredentialsAndCompletedPairingBeforeProfileCleanup() {
        fun allowed(identity: Boolean, credential: Boolean, paired: Boolean = true) =
            CarProfilePolicy.confirmedForDrop(HeadUnitProfiles.HONDA_HFT1.id,
                PairingEvidence(identity, credential).mayDropProfiles) { paired }
        assertFalse(allowed(false, false))
        assertFalse(allowed(true, false))
        assertFalse(allowed(false, true))
        assertFalse(allowed(true, true, paired = false)) // /info saved the marker, RECORD not accepted yet
        assertTrue(allowed(true, true))
    }

    @Test fun hondaFirstPairKeepsAudioAcrossDelayedAclCheckAndPlaybackCallbacksUntilDisconnect() {
        val guard = CarProfilePolicy.HondaAudio()
        val peer = "AA:BB:CC:DD:EE:01"
        var paired = false
        fun allowed() = guard.allows(HeadUnitProfiles.HONDA_HFT1.id, peer) { paired }
        assertFalse(allowed())
        assertTrue(guard.protect(peer.lowercase()))
        paired = true
        assertFalse(allowed()) // ACL +4s after RECORD
        assertFalse(guard.protect(peer, fromRecord = true))
        assertFalse(allowed()) // later HFP or A2DP callback
        assertTrue(guard.allows(HeadUnitProfiles.HONDA_HFT1.id, "AA:BB:CC:DD:EE:02") { true })
        for (profile in listOf(HeadUnitProfiles.GENERIC, HeadUnitProfiles.BMW_ID85, HeadUnitProfiles.AUDI_MIB3)) {
            assertTrue(guard.allows(profile.id, peer) { error("unrelated profile read pairing history") })
            assertTrue(CarProfilePolicy.confirmedForDrop(profile.id, true) { error("unrelated outbound") })
            assertFalse(CarProfilePolicy.confirmedForDrop(profile.id, false) { true })
        }
        assertTrue(guard.disconnected(peer, guard.lifetime))
        assertFalse(guard.protect(peer.lowercase(), fromRecord = true))
        assertTrue(allowed()) // next ACL, genuine paired reconnect
        assertTrue(guard.protect(peer)) // an accepted first-pair RFCOMM can arm protection again
        assertFalse(allowed())
        guard.clear()
        assertTrue(guard.protect(peer, fromRecord = true)) // standby socket preceded the guard
        assertFalse(allowed())
    }

    @Test fun hondaDisconnectSurvivesConcurrentAdmissionButCannotClearANewGuard() {
        val peer = "AA:BB:CC:DD:EE:01"
        for (fromRecord in listOf(false, true)) {
            val guard = CarProfilePolicy.HondaAudio()
            val received = guard.lifetime
            assertTrue(guard.protect(peer, fromRecord))
            assertTrue(guard.disconnected(peer.lowercase(), received))
            assertFalse(guard.protect(peer, fromRecord = true))
            assertTrue(guard.allows(HeadUnitProfiles.HONDA_HFT1_ID, peer) { true })

            guard.clear() // stop/start or profile change, same address
            assertTrue(guard.protect(peer))
            assertFalse(guard.disconnected(peer, received))
            assertTrue(guard.protects(peer))
        }
    }

    @Test fun startupNeedsALockedPairedCarAndCoalescesRepeatedStarts() {
        val checks = CarProfilePolicy.StartupChecks()
        val cars = setOf("AA:BB:CC:DD:EE:01", "AA:BB:CC:DD:EE:02")
        org.junit.Assert.assertFalse(checks.claim(1, null, cars::contains))
        org.junit.Assert.assertFalse(checks.claim(1, "headset", cars::contains))
        org.junit.Assert.assertTrue(checks.claim(1, cars.first(), cars::contains))
        org.junit.Assert.assertFalse(checks.claim(1, cars.first().lowercase()) { error("duplicate") })
        org.junit.Assert.assertTrue(checks.claim(2, cars.first(), cars::contains))
        org.junit.Assert.assertTrue(checks.claim(3, cars.last(), cars::contains))
    }


    @Test fun targetChangeBetweenProfilesRetiresOldSweepEvenWhenSameMacReturns() {
        val gate = ProfileDropGate()
        val checks = CarProfilePolicy.StartupChecks()
        var epoch = 1L
        var target = "A"
        val dropped = mutableListOf<String>()
        fun switchTo(next: String) = gate.admit { epoch++; target = next }
        fun drop(captured: Long) = gate.dropIfCurrent({ epoch == captured && target == "A" }) {
            dropped.add(target)
        }
        assertTrue(checks.claim(epoch, target) { true })
        assertTrue(drop(1L))
        switchTo("B")
        assertFalse(drop(1L))
        switchTo("A")
        assertFalse(drop(1L))
        assertTrue(checks.claim(epoch, target) { true })
        assertTrue(drop(epoch))
        assertEquals(listOf("A", "A"), dropped)
    }

    @Test fun preservingCallsExcludesOnlyHfpFromDisconnectAndWaitTargets() {
        val normal = BtProfiles.targetProfiles(keepCallAudio = false)
        val corsair = BtProfiles.targetProfiles(keepCallAudio = true)
        assertTrue(android.bluetooth.BluetoothProfile.HEADSET in normal)
        assertEquals(normal - android.bluetooth.BluetoothProfile.HEADSET, corsair)
        assertTrue(android.bluetooth.BluetoothProfile.A2DP in corsair)
        assertTrue(android.bluetooth.BluetoothProfile.LE_AUDIO in corsair)
    }

    @Test fun stoppingDuringProfileLookupCancelsDropsAndIgnoresLateCallbacks() {
        val cache = mutableMapOf<Int, Any>()
        val old = ProfileProxyRequest(cache, 1)
        val started = CountDownLatch(1)
        val result = AtomicReference<Boolean>()
        val worker = thread {
            started.countDown()
            val service = old.await(10_000)
            val dropped = ProfileDropGate().dropIfCurrent({ true }) { error("cancelled profile drop") }
            result.set(service == null && Thread.currentThread().isInterrupted && !dropped)
        }
        assertTrue(started.await(2, TimeUnit.SECONDS))
        worker.interrupt()
        worker.join(2_000)
        assertFalse(worker.isAlive)
        assertEquals(true, result.get())
        assertFalse(old.connected(Any()))
        assertTrue(cache.isEmpty())

        val next = ProfileProxyRequest(cache, 1)
        val headset = Any()
        assertTrue(next.connected(headset))
        old.disconnected()
        assertSame(headset, next.await(0))
        next.disconnected()
        assertTrue(cache.isEmpty())
    }

    @Test fun profileTimeoutAndConcurrentRequestsCannotReplaceTheLiveProxy() {
        val cache = mutableMapOf<Int, Any>()
        val expired = ProfileProxyRequest(cache, 1)
        assertNull(expired.await(0))
        assertFalse(expired.connected(Any()))
        val first = ProfileProxyRequest(cache, 1)
        val second = ProfileProxyRequest(cache, 1)
        val headset = Any()
        assertTrue(first.connected(headset))
        assertFalse(second.connected(Any()))
        second.disconnected()
        assertSame(headset, second.await(0))
        assertSame(headset, first.await(0))
    }

    @Test fun protectedAdmissionCancelsPendingDropsIncludingTheSecondProfile() {
        val gate = ProfileDropGate()
        var generation = 0
        var active = false
        val before = generation
        var drops = 0
        fun drop(epoch: Int) = gate.dropIfCurrent({ !active && epoch == generation }) { drops++ }
        assertTrue(drop(before))
        gate.admit { active = true; generation++ }
        assertFalse(drop(before))
        assertFalse(drop(generation))
        active = false
        assertFalse(drop(before))
        assertTrue(drop(generation))
        org.junit.Assert.assertEquals(2, drops)
    }

    @Test fun manualSessionKeepsGuardWhenAutoConnectIsOff() {
        assertTrue(CarProfilePolicy.shouldGuard(true, false, true))
        assertFalse(CarProfilePolicy.shouldGuard(true, false, false))
    }

    @Test fun standbyRequiresAutoConnectAndReceiverProfileConsent() {
        assertTrue(CarProfilePolicy.shouldGuard(true, true, false))
        assertFalse(CarProfilePolicy.shouldGuard(false, true, false))
        assertFalse(CarProfilePolicy.shouldGuard(false, true, true))
        assertFalse(CarProfilePolicy.shouldGuard(false, false, true))
    }

    @Test fun onlyTargetCarIsTouched() {
        assertTrue(
            CarProfilePolicy.shouldEnforce(
                targetAddress = "9C:DF:03:5D:FB:90",
                eventAddress = "9c:df:03:5d:fb:90",
                nowMillis = 10_000,
                lastEnforceAtMillis = 0,
            ),
        )
        assertFalse(
            "别的设备（耳机/手表）不碰",
            CarProfilePolicy.shouldEnforce(
                targetAddress = "9C:DF:03:5D:FB:90",
                eventAddress = "B0:A3:F2:D4:FA:30",
                nowMillis = 10_000,
                lastEnforceAtMillis = 0,
            ),
        )
    }

    @Test fun unknownTargetIsIgnored() {
        assertFalse(
            CarProfilePolicy.shouldEnforce(
                targetAddress = null,
                eventAddress = "9C:DF:03:5D:FB:90",
                nowMillis = 10_000,
                lastEnforceAtMillis = 0,
            ),
        )
        assertFalse(
            CarProfilePolicy.shouldEnforce(
                targetAddress = "  ",
                eventAddress = "9C:DF:03:5D:FB:90",
                nowMillis = 10_000,
                lastEnforceAtMillis = 0,
            ),
        )
    }

    @Test fun throttlePreventsFightingWithCarReconnect() {
        val interval = CarProfilePolicy.MIN_INTERVAL_MILLIS
        assertFalse(
            "同一地址 3s 内不重复断",
            CarProfilePolicy.shouldEnforce(
                targetAddress = "9C:DF:03:5D:FB:90",
                eventAddress = "9C:DF:03:5D:FB:90",
                nowMillis = 10_000 + interval - 1,
                lastEnforceAtMillis = 10_000,
            ),
        )
        assertTrue(
            "超过节流窗口允许再断一次",
            CarProfilePolicy.shouldEnforce(
                targetAddress = "9C:DF:03:5D:FB:90",
                eventAddress = "9C:DF:03:5D:FB:90",
                nowMillis = 10_000 + interval,
                lastEnforceAtMillis = 10_000,
            ),
        )
    }
}
