package io.github.hypercar.iap2

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class Iap2DeviceUuidTest {
    @get:Rule val directory = TemporaryFolder()

    private val first = "6A6FC8DE-04B9-47EE-8E0B-2A05DCB06B63"
    private val second = "666F4937-F902-4DCB-A057-81DEAC0E9D4B"

    @Test fun allBmwProfilesReuseTheSameWireValueAndFingerprintAfterRestart() {
        val file = File(directory.root, "bmw-iap2-device-uuid")
        val initial = Iap2DeviceUuidStore(file, first).resolve("bmw_id85")
        val restartedProcess = Iap2DeviceUuidStore(file, second)
        val restarted = restartedProcess.resolve("bmw_id85")

        assertEquals(first, file.readText())
        assertEquals(initial.value, restarted.value)
        for (profile in listOf("bmw_id6", "bmw_id9", "bmw_custom")) {
            assertEquals(profile, restarted, restartedProcess.resolve(profile))
        }
        assertEquals("installation", restarted.scope)
        assertTrue(initial.diagnosticFields().contains("uuid_storage=created"))
        assertTrue(restarted.diagnosticFields().contains("uuid_storage=loaded"))
        assertEquals(initial.diagnosticFields().substringAfter("uuid_fingerprint="),
            restarted.diagnosticFields().substringAfter("uuid_fingerprint="))
        assertEquals(first, Iap2Csm.parseParams(restarted.parameters()).single().asStringOrNull())
        assertTrue(restarted.diagnosticFields().contains("uuid_scope=installation"))
        assertFalse(restarted.diagnosticFields().contains(first))
    }

    @Test fun otherProfilesKeepTheirProcessIdentityAndNeverCreateTheFile() {
        val file = File(directory.root, "bmw-iap2-device-uuid")
        val store = Iap2DeviceUuidStore(file, first)

        for (profile in listOf("motorcycle_generic", "audi_mib3", "generic", "")) {
            assertEquals(first, store.resolve(profile).value)
            assertEquals("process", store.resolve(profile).scope)
        }
        assertFalse(file.exists())
    }

    @Test fun invalidDiskValueIsReplacedAndWriteFailureRetainsTheProcessValue() {
        val file = directory.newFile().apply { writeText("invalid") }
        assertEquals(first, Iap2DeviceUuidStore(file, first).resolve("bmw_id85").value)
        assertEquals(first, file.readText())

        val missingParent = File(directory.root, "missing/device-uuid")
        val store = Iap2DeviceUuidStore(missingParent, second)
        val fallback = store.resolve("bmw_id85")
        assertEquals(second, fallback.value)
        assertEquals("persistence_failed", fallback.scope)
        assertEquals(fallback, store.resolve("bmw_id85"))
    }

    @Test fun transientWriteFailureCanPersistTheSameValueOnTheOtherTransport() {
        val target = File(directory.root, "unavailable/device-uuid")
        val process = Iap2DeviceUuidStore(target, first)
        assertEquals("persistence_failed", process.resolve("bmw_id6").scope)

        assertTrue(target.parentFile!!.mkdir())
        val retried = process.resolve("bmw_id9")
        assertEquals(first, retried.value)
        assertEquals("installation", retried.scope)
        assertEquals(first, Iap2DeviceUuidStore(target, second).resolve("bmw_id85").value)
    }

    @Test fun storageRecoveryDoesNotReplaceAnExistingIdentityOrChangeAnAdvertisedValue() {
        val target = File(directory.root, "unavailable/device-uuid")
        val process = Iap2DeviceUuidStore(target, first)
        assertEquals(first, process.resolve("bmw_id85").value)

        assertTrue(target.parentFile!!.mkdir())
        target.writeText(second.lowercase())
        val held = process.resolve("bmw_id85")
        assertEquals(first, held.value)
        assertEquals("conflict", held.storage)
        assertEquals(second.lowercase(), target.readText())
        assertEquals(second.lowercase(), Iap2DeviceUuidStore(target, first).resolve("bmw_id85").value)
    }
}
