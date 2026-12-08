package io.github.hypercar.settings

import android.content.SharedPreferences
import io.github.hypercar.bluetooth.CarTargetPolicy
import io.github.hypercar.net.PhoneIdentitySnapshot
import java.lang.reflect.Proxy
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class PhoneIdentityPreferencesTest {
    private val receiverA = "24:11:22:33:44:55"
    private val receiverB = "24:66:77:88:99:00"
    private val generated = "F6:6F:1B:BF:FC:CE"
    private val hardware = "84:AE:DE:56:D3:76"

    @Test fun invalidLegacyTargetCannotBlockFirstPairing() {
        for (address in listOf("24:11:22:33:44", "FF:FF:FF:FF:FF:FF", " ff:ff:ff:ff:ff:ff ")) {
            withPreferences(mapOf("target_car_mac" to address, "target_car_name" to "Old car",
                "paired_cars" to setOf("$receiverA|Previously paired|1"))) {
                assertNull(address, SettingsStore.targetCarMac)
                assertNull(address, SettingsStore.targetCarName)
                assertTrue(address, CarTargetPolicy.acceptsIncoming(SettingsStore.targetCarMac, receiverB))
                assertTrue(address, SettingsStore.isCarPaired(receiverA))
            }
        }
    }

    @Test fun validLegacyTargetAndItsNameKeepTheirPairingFilter() = withPreferences(
        mapOf("target_car_mac" to receiverA.lowercase(), "target_car_name" to "Selected car")
    ) {
        assertEquals(receiverA, SettingsStore.targetCarMac)
        assertEquals("Selected car", SettingsStore.targetCarName)
        assertTrue(CarTargetPolicy.acceptsIncoming(SettingsStore.targetCarMac, receiverA))
        assertFalse(CarTargetPolicy.acceptsIncoming(SettingsStore.targetCarMac, receiverB))
        for (address in listOf("24:66:77:88:99", "FF:FF:FF:FF:FF:FF")) {
            SettingsStore.setTargetCar(address, "Invalid target")
            assertNull(address, SettingsStore.targetCarMac)
            assertNull(address, SettingsStore.targetCarName)
        }
    }

    @Test fun profileFallbackIsLocalizedOnlyForDisplayAndNeverBecomesATargetAlias() = withPreferences {
        SettingsStore.markCarPaired(receiverA, "丰田 Toyota", "toyota_wildlander")
        val history = PairedReceiver.fromRecord(SettingsStore.pairedCars.single())!!
        assertEquals("Toyota", history.displayName { id -> "Toyota".takeIf { id == "toyota_wildlander" } })
        assertNull(history.deviceName)
        assertTrue(SettingsStore.isCarPaired(receiverA))
        assertNotNull(SettingsStore.pairedCarAt(receiverA))

        SettingsStore.markCarPaired(receiverA, "丰田 Toyota")
        val named = PairedReceiver.fromRecord(SettingsStore.pairedCars.single())!!
        assertEquals("丰田 Toyota", named.displayName { "Toyota" })
        assertEquals("丰田 Toyota", named.deviceName)
    }

    @Test fun unnamedReconnectPreservesAnAmbiguousHistoricalAlias() =
        withPreferences(mapOf("paired_cars" to setOf("$receiverA|丰田 Toyota|1"))) {
            SettingsStore.markCarPaired(receiverA, "丰田 Toyota", "toyota_wildlander")
            val historical = PairedReceiver.fromRecord(SettingsStore.pairedCars.single())!!
            assertEquals("丰田 Toyota", historical.deviceName)
            assertEquals("丰田 Toyota", historical.displayName { "Toyota" })
        }

    @Test fun clearingManualAddressAlsoRevokesThePreviousControllerObservation() =
        withPreferences(mapOf("bmw_id85_observed_hardware_mac" to hardware)) { values ->
            SettingsStore.manualBtMac = null
            assertNull(values["bmw_id85_observed_hardware_mac"])
        }

    @Test fun legacyAndAutomaticAddressesKeepTheirOwnProvenanceAcrossReads() =
        withPreferences(mapOf("manual_bt_mac" to generated)) { values ->
            val saved = SettingsStore.savedPhoneMac
            assertEquals(PhoneMacSource.HISTORY, saved.selection().source)
            assertTrue(saved.selection().explicit)
            values["manual_bt_mac_explicit"] = true
            assertEquals(PhoneMacSource.EXPLICIT, saved.selection().source)
            values["manual_bt_mac_explicit"] = false
            assertEquals(PhoneMacSource.HISTORY, saved.selection().source)
            assertFalse(saved.selection().explicit)

            saved.edit(null)
            assertTrue(saved.remember(saved.ticket(), generated, PhoneMacSource.GENERATED))
            assertEquals(PhoneMacSource.GENERATED, saved.selection().source)
            saved.edit(hardware)
            assertEquals(PhoneMacSource.EXPLICIT, saved.selection().source)
            saved.edit(null)
            assertTrue(saved.remember(saved.ticket(), hardware, PhoneMacSource.HARDWARE))
            assertEquals(PhoneMacSource.HARDWARE, saved.selection().source)
            values["manual_bt_mac"] = generated
            assertEquals(PhoneMacSource.HISTORY, saved.selection().source)
        }

    @Test fun controllerObservationIsRevisionScopedAndLeavesTheSharedAddressAlone() =
        withPreferences(mapOf("manual_bt_mac" to generated)) {
            val saved = SettingsStore.savedPhoneMac
            val ticket = saved.ticket()
            assertFalse(SettingsStore.rememberId85ObservedHardwareMac(ticket, "02:00:00:00:00:00"))
            assertTrue(SettingsStore.rememberId85ObservedHardwareMac(ticket, hardware.lowercase()))
            assertEquals(hardware, SettingsStore.id85ObservedHardwareMac)
            assertEquals(generated, saved.selection().address)
            assertEquals(PhoneMacSource.HISTORY, saved.selection().source)
            saved.edit(null)
            assertFalse(SettingsStore.rememberId85ObservedHardwareMac(ticket, hardware))
            assertNull(SettingsStore.id85ObservedHardwareMac)
            assertNull(SettingsStore.manualBtMac)
        }

    @Test fun controllerObservationFillsAnEmptySharedAddressAndCanBeRetried() {
        for (initial in listOf(emptyMap(), mapOf("bmw_id85_observed_hardware_mac" to hardware))) {
            withPreferences(initial) {
                val saved = SettingsStore.savedPhoneMac
                assertTrue(SettingsStore.rememberId85ObservedHardwareMac(saved.ticket(), hardware.lowercase()))
                assertEquals(hardware, SettingsStore.id85ObservedHardwareMac)
                assertEquals(hardware, SettingsStore.manualBtMac)
                assertEquals(PhoneMacSource.HARDWARE, saved.selection().source)
                assertFalse(saved.selection().explicit)
                assertFalse(SettingsStore.rememberId85ObservedHardwareMac(saved.ticket(), hardware))
            }
        }
    }

    @Test fun controllerObservationPreservesPreviouslySavedAddressForEverySource() {
        for (source in PhoneMacSource.entries) {
            withPreferences {
                val saved = SettingsStore.savedPhoneMac
                if (source == PhoneMacSource.EXPLICIT) saved.edit(generated)
                else assertTrue(saved.remember(saved.ticket(), generated, source))
                val existing = saved.selection()
                assertTrue(SettingsStore.rememberId85ObservedHardwareMac(saved.ticket(), hardware))
                assertEquals(hardware, SettingsStore.id85ObservedHardwareMac)
                assertEquals(existing, saved.selection())
            }
        }
    }

    @Test fun clearingAnAcceptedManualAddressRestoresAutomaticSelectionAcrossSessions() =
        withPreferences(mapOf("bmw_id85_phone_identity_bt_246677889900" to generated)) {
            runTest {
                val saved = SettingsStore.savedPhoneMac
                fun snapshot() = PhoneIdentitySnapshot(
                    readId85HardwareMac = { SettingsStore.id85ObservedHardwareMac },
                    rememberId85HardwareMac = { ticket, value -> SettingsStore.rememberId85ObservedHardwareMac(ticket, value) },
                )
                suspend fun PhoneIdentitySnapshot.connect(receiver: String) =
                    pinForReceiver(receiver, saved::selection, { hardware }, { SettingsStore.stableDeviceId }) {
                        SettingsStore.confirmedId85PhoneIdentity(receiver)?.let { record ->
                            PhoneIdentitySnapshot.CarConfirmation(receiver, record.address, record.source, record.controllerMatched)
                        }
                    }

                SettingsStore.markCarPaired(receiverB, "B")
                assertEquals(hardware, snapshot().connect(receiverA).address)
                assertEquals(hardware, SettingsStore.manualBtMac)
                val custom = "02:44:66:88:AA:CC"
                SettingsStore.manualBtMac = custom
                val manualSession = snapshot()
                val manual = manualSession.connect(receiverA)
                assertEquals(custom, manual.address)
                SettingsStore.markCarPaired(receiverA, "A")
                assertTrue(manualSession.withReceiverIdentity(receiverA, manual) {
                    saved.rememberForRevision(manual.settingsRevision) {
                        SettingsStore.rememberConfirmedId85PhoneIdentity(receiverA, manual.address, manual.source, manual.controllerMatched)
                    }
                })
                SettingsStore.manualBtMac = null
                val resumed = snapshot().connect(receiverA)
                assertEquals(hardware, resumed.address)
                assertEquals(PhoneMacSource.HARDWARE, resumed.source)
                assertEquals(hardware, SettingsStore.manualBtMac)
                val other = snapshot().connect(receiverB)
                assertEquals(generated, other.address)
                assertEquals(PhoneMacSource.HISTORY, other.source)
            }
        }

    @Test fun receiverConfirmationTracksControllerEvidenceForTheSameCarAndAddress() =
        withPreferences(mapOf("bmw_id85_phone_identity_bt_241122334455" to generated)) {
            SettingsStore.markCarPaired(receiverA, "A")
            assertEquals(ConfirmedPhoneMac(generated, PhoneMacSource.HISTORY, false),
                SettingsStore.confirmedId85PhoneIdentity(receiverA))
            assertFalse(SettingsStore.rememberConfirmedId85PhoneIdentity(receiverB, generated, PhoneMacSource.HARDWARE, true))
            SettingsStore.markCarPaired(receiverB, "B")
            assertTrue(SettingsStore.rememberConfirmedId85PhoneIdentity(receiverB, generated, PhoneMacSource.GENERATED, false))
            assertTrue(SettingsStore.rememberConfirmedId85PhoneIdentity(receiverA, hardware, PhoneMacSource.HARDWARE, true))
            assertFalse(SettingsStore.rememberConfirmedId85PhoneIdentity(receiverA, hardware, PhoneMacSource.HISTORY, false))
            assertEquals(ConfirmedPhoneMac(hardware, PhoneMacSource.HARDWARE, true),
                SettingsStore.confirmedId85PhoneIdentity(receiverA))
            assertEquals(ConfirmedPhoneMac(generated, PhoneMacSource.GENERATED, false),
                SettingsStore.confirmedId85PhoneIdentity(receiverB))
            assertTrue(SettingsStore.rememberConfirmedId85PhoneIdentity(receiverA, generated, PhoneMacSource.EXPLICIT, false))
            assertEquals(ConfirmedPhoneMac(generated, PhoneMacSource.EXPLICIT, false),
                SettingsStore.confirmedId85PhoneIdentity(receiverA))
            SettingsStore.forgetCarPairing(receiverA)
            SettingsStore.markCarPaired(receiverA, "A")
            assertNull(SettingsStore.confirmedId85PhoneIdentity(receiverA))
            assertNotNull(SettingsStore.confirmedId85PhoneIdentity(receiverB))
            SettingsStore.forgetAllCarPairings()
            SettingsStore.markCarPaired(receiverB, "B")
            assertNull(SettingsStore.confirmedId85PhoneIdentity(receiverB))
        }

    private fun withPreferences(initial: Map<String, Any> = emptyMap(), test: (MutableMap<String, Any>) -> Unit) {
        val values = initial.toMutableMap()
        val editor = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(SharedPreferences.Editor::class.java)) { self, method, args ->
            when (method.name) {
                "putString", "putBoolean", "putStringSet" -> self.also {
                    val value = args[1]
                    if (value == null) values.remove(args[0]) else values[args[0] as String] = value
                }
                "remove" -> self.also { values.remove(args[0]) }
                "apply" -> null
                else -> error(method.name)
            }
        }
        val preferences = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(SharedPreferences::class.java)) { _, method, args ->
            when (method.name) {
                "getString", "getBoolean", "getStringSet" -> values[args[0]] ?: args[1]
                "contains" -> values.containsKey(args[0])
                "getAll" -> values.toMap()
                "edit" -> editor
                else -> error(method.name)
            }
        }
        val field = SettingsStore::class.java.getDeclaredField("prefs").apply { isAccessible = true }
        val original = field.get(SettingsStore)
        try {
            field.set(SettingsStore, preferences)
            test(values)
        } finally {
            field.set(SettingsStore, original)
        }
    }
}
