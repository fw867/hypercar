package io.github.hypercar.session

import io.github.hypercar.iap2.CarPlayEndpoint
import io.github.hypercar.iap2.Iap2EndpointGeneration
import io.github.hypercar.net.BluetoothHotspot
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Test

class AudiBoundDiscoveryTest {
    @Test fun lateQueryCannotReturnAfterRebindingEvenOnSameNetwork() = runBlocking {
        for (network in listOf(1, 2)) {
            val discovery = AudiBoundDiscovery<Int>()
            val original = discovery.bind("audi_mib3", 1, credentials)!!
            assertNull(discovery.query(original, current = { true }) { start ->
                assertTrue(start())
                discovery.bind("audi_mib3", network, credentials)
                "old"
            })
            val replacement = discovery.binding!!
            assertEquals("fresh", discovery.query(replacement, current = { true }) { start ->
                assertTrue(start())
                "fresh"
            })
        }
    }

    private val credentials = CarPlayEndpoint("Audi", "test-password", 0, null, null, null, emptyList(), null,
        bluetoothHotspot = BluetoothHotspot.fromPeer("12:34:56:78:9A:BC", "Audi"))

    @Test fun cacheMissAllowsLate5703DiscoveryWithoutReopeningCacheOrScan() = runBlocking {
        val discovery = AudiBoundDiscovery<Int>()
        val source = Iap2EndpointGeneration(42)
        val live = credentials.copy(sourceGeneration = source, legacyWifiConfiguration = true)
        val waiting = EndpointWait.CACHE_MISS
        assertFalse(waiting.allowProbes)
        assertNull(discovery.bindingFor(1, waiting, profileRequiresActivation = false))
        val early = credentials.copy(sourceGeneration = source)
        discovery.bind("audi_mib3", 1, early)
        assertNull(discovery.bindingFor(1, waiting, profileRequiresActivation = false))
        // An AP-only 0x4301 may have already advertised this same SSID. Recheck
        // the binding when 0x5703 arrives, even if its password did not change.
        assertFalse(discovery.needsRebind(1, early, waiting))
        assertFalse(discovery.needsRebind(1, live, EndpointWait.INVITATION_ONLY))
        assertTrue(discovery.needsRebind(1, live, waiting))
        val late = checkNotNull(discovery.bind("audi_mib3", 1, live))
        assertFalse(discovery.needsRebind(1, live, waiting))
        assertNull(discovery.bindingFor(2, waiting, profileRequiresActivation = false))
        assertNull(discovery.bindingFor(1, waiting, profileRequiresActivation = true))
        assertNull(discovery.bindingFor(1, EndpointWait.INVITATION_ONLY, profileRequiresActivation = false))
        val ready = checkNotNull(discovery.bindingFor(1, waiting, profileRequiresActivation = false))
        assertSame(late, ready)
        assertEquals(7100, discovery.query(ready, current = { true }) { start -> if (start()) 7100 else null })
        source.retire()
        assertNull(discovery.bindingFor(1, waiting, profileRequiresActivation = false))
    }

    @Test fun onlyAudiCanProbeAndTheBudgetSurvivesRebinding() = runBlocking {
        val discovery = AudiBoundDiscovery<Int>()
        for (profile in listOf("bmw_id6", "bmw_id85", "bmw_id9", "volkswagen_mib"))
            assertNull(discovery.bind(profile, 1, credentials))
        val first = checkNotNull(discovery.bind("audi_mib3", 1, credentials))
        assertEquals(1, discovery.query(first, current = { true }) { start -> if (start()) 1 else null })
        val replacement = checkNotNull(discovery.bind("audi_mib3", 2, credentials))
        assertFalse(discovery.isCurrent(first))
        repeat(2) {
            assertEquals(2, discovery.query(replacement, current = { true }) { start -> if (start()) 2 else null })
        }
        assertFalse(discovery.mayProbe(replacement))
    }

    @Test fun declaredEndpointTakesPriorityOverDiscovery() {
        val discovery = AudiBoundDiscovery<Int>()
        assertNull(discovery.bind("audi_mib3", 1,
            credentials.copy(airPlayPort = 7000, ipAddresses = listOf("10.174.189.1"))))
    }

    @Test fun renegotiationInvalidatesAnAlreadyStartedBrowse() {
        val source = Iap2EndpointGeneration()
        val discovery = AudiBoundDiscovery<Int>()
        val binding = checkNotNull(discovery.bind("audi_mib3", 1, credentials.copy(sourceGeneration = source)))
        assertTrue(discovery.mayProbe(binding))
        source.retire()
        assertFalse(discovery.isCurrent(binding))
        assertFalse(discovery.mayProbe(binding))
    }

    @Test fun priorityEventCancelsAnActiveQueryAndLeavesTheNextQueryAvailable() = runBlocking {
        val discovery = AudiBoundDiscovery<Int>()
        val binding = checkNotNull(discovery.bind("audi_mib3", 1, credentials))
        val queryStarted = CompletableDeferred<Unit>()
        val first = async {
            discovery.query<String>(binding, current = { true }) { start ->
                assertTrue(start())
                queryStarted.complete(Unit)
                awaitCancellation()
            }
        }
        withTimeout(1_000) {
            queryStarted.await()
            discovery.cancelQuery { false }
            yield()
            assertTrue(first.isActive)
            discovery.cancelQuery()
            assertNull(first.await())
        }
        assertEquals("fresh", discovery.query(binding, current = { true }) { start -> if (start()) "fresh" else null })
    }

    @Test fun cancellationBeforeFirstSendPreservesAllThreeQueries() = runBlocking {
        val discovery = AudiBoundDiscovery<Int>()
        val binding = checkNotNull(discovery.bind("audi_mib3", 1, credentials))
        var current = true
        assertNull(discovery.query<String>(binding, current = { current }) { start ->
            discovery.cancelQuery(whileCurrent = { false })
            current = false
            assertFalse(start())
            null
        })
        current = true
        repeat(3) {
            assertEquals("sent", discovery.query(binding, current = { current }) { start -> if (start()) "sent" else null })
        }
        assertFalse(discovery.mayProbe(binding))
    }
}
