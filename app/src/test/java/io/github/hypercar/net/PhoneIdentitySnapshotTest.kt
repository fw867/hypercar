package io.github.hypercar.net

import io.github.hypercar.settings.PhoneMacSource
import io.github.hypercar.settings.SavedPhoneMac
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class PhoneIdentitySnapshotTest {
    private val a = "02:11:22:33:44:55"
    private val b = "02:66:77:88:99:00"
    private val confirmed = PhoneIdentitySnapshot.CarConfirmation("24:11:22:33:44:55", b)
    private val second = PhoneIdentitySnapshot.CarConfirmation("24:66:77:88:99:00", "02:33:66:99:00:22")

    private suspend fun PhoneIdentitySnapshot.resolve(selection: String?, provider: suspend () -> String?, stable: () -> String) =
        pin({ SavedPhoneMac.Selection(selection, 0) }, { provider() }, stable).address

    @Test fun clearingAfterBluetoothPinsFallbackBeforeAirplayStartsSurvivesFirstFrame() = runTest {
        var saved: String? = b
        val settings = SavedPhoneMac({ saved }, { saved = it })
        val snapshot = PhoneIdentitySnapshot()
        val bluetooth = snapshot.pin(settings::selection, { a }) { b }
        assertEquals(b, bluetooth.address)
        settings.edit(null)
        val airplay = snapshot.pin(settings::selection, { a }) { b }
        assertSame(bluetooth, airplay)
        assertFalse(settings.remember(airplay.settingsRevision, airplay.address))
        assertNull(saved)

        snapshot.invalidate() // Fresh invitation with the same peer and possibly the very same MAC.
        val next = snapshot.pin(settings::selection, { null }) { b }
        assertEquals(b, next.address)
        assertFalse(settings.remember(airplay.settingsRevision, airplay.address))
        assertTrue(settings.remember(next.settingsRevision, next.address))
    }

    @Test fun editDuringAirplayLookupCannotGiveOldResultANewRevision() = runTest {
        var saved: String? = null
        val settings = SavedPhoneMac({ saved }, { saved = it })
        val snapshot = PhoneIdentitySnapshot()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val first = async {
            snapshot.pin(settings::selection, { entered.complete(Unit); release.await(); null }) { b }
        }
        entered.await()
        settings.edit(a)
        settings.edit(null)
        release.complete(Unit)
        val airplay = first.await()
        assertSame(airplay, snapshot.pin(settings::selection, { a }) { b })
        assertFalse(settings.remember(airplay.settingsRevision, airplay.address))
        assertNull(saved)
    }

    private suspend fun PhoneIdentitySnapshot.prefetchAddress(selection: String?, provider: suspend () -> String?) =
        prefetch({ SavedPhoneMac.Selection(selection, 0) }, { provider() })

    @Test fun reservedMalformedAndMulticastAddressesCannotBecomePhoneIdentity() {
        for (value in listOf(null, "", "02:00:00:00:00:00", "00:00:00:00:00:00",
            "FF:FF:FF:FF:FF:FF", "03:11:22:33:44:55", "not a MAC"))
            assertNull(value, PhoneIdentitySnapshot.normalize(value))
        assertEquals(a, PhoneIdentitySnapshot.normalize(" 02:11:22:33:44:55 "))
        assertEquals("AC:DE:12:34:56:78", PhoneIdentitySnapshot.normalize("ac:de:12:34:56:78"))
    }

    @Test fun concurrentTransportReadersShareTheFirstResolvedIdentity() = runTest {
        val snapshot = PhoneIdentitySnapshot()
        var queries = 0
        val provider: suspend () -> String = { queries++; delay(20); a }
        val first = async { snapshot.resolve(null, provider) { b } }
        val second = async { snapshot.resolve(null, provider) { b } }
        assertEquals(a, first.await()); assertEquals(a, second.await())
        assertEquals(1, queries)
    }

    @Test fun confirmedCarIdentityPinsImmediatelyEvenWhileHardwarePrefetchIsRunning() = runTest {
        val snapshot = PhoneIdentitySnapshot()
        val lookup = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val selection = { SavedPhoneMac.Selection(null, 0) }
        val prefetch = async {
            snapshot.prefetch(selection) { lookup.complete(Unit); release.await(); a }
        }
        lookup.await()
        val known = snapshot.pinForReceiver(confirmed.receiver, selection,
            { error("confirmed identity must skip hardware") }, { a }) { confirmed }
        assertEquals(b, known.address)
        assertEquals(confirmed.receiver, known.confirmedReceiver)
        assertSame(known, snapshot.pinWithoutLookup(confirmed.receiver.lowercase(), selection, { a }) { null })
        release.complete(Unit)
        assertEquals(a, prefetch.await())
        assertSame(known, snapshot.pinForReceiver(confirmed.receiver, selection, { a }, { a }) { confirmed })
    }

    @Test fun automaticPhonePreferenceCannotReplaceAConfirmedCarIdentity() = runTest {
        val snapshot = PhoneIdentitySnapshot()
        val select = { SavedPhoneMac.Selection(a, 0, explicit = false) }
        assertEquals(b, snapshot.pinForReceiver(confirmed.receiver, select,
            { error("unexpected hardware lookup") }, { a }) { confirmed }.address)
        snapshot.invalidate()
        val manual = { SavedPhoneMac.Selection(a, 1, explicit = true) }
        val overridden = snapshot.pinForReceiver(confirmed.receiver, manual,
            { error("unexpected hardware lookup") }, { a }) { confirmed }
        assertEquals(a, overridden.address)
        assertNull(overridden.confirmedReceiver)
    }

    @Test fun automaticPeerChangeKeepsIndependentBluetoothAndAirplayIdentities() = runTest {
        val snapshot = PhoneIdentitySnapshot()
        val selection = { SavedPhoneMac.Selection(a, 0, explicit = false) }
        val unknown = snapshot.pin(selection, { error("saved hardware address is available") }) { a }
        val firstBt = snapshot.pinForReceiver(confirmed.receiver, selection, { error("known receiver") }, { a }) { confirmed }
        val secondWifi = snapshot.pinWithoutLookup(second.receiver, selection, { a }) { second }
        val secondBt = snapshot.pinForReceiver(second.receiver, selection, { error("known receiver") }, { a }) { second }
        assertEquals(a, unknown.address)
        assertEquals(b, firstBt.address)
        assertEquals(second.address, secondWifi.address)
        assertSame(secondWifi, secondBt)
        assertSame(firstBt, snapshot.pinWithoutLookup(confirmed.receiver, selection, { a }) { confirmed })
        assertFalse(snapshot.withReceiverIdentity(second.receiver, firstBt) { fail("wrong car confirmation"); true })
        assertTrue(snapshot.withReceiverIdentity(second.receiver, secondWifi) { true })
        snapshot.invalidate()
        assertFalse(snapshot.withReceiverIdentity(second.receiver, secondWifi) { fail("old round confirmation"); true })
    }

    @Test fun firstWifiPinWinsForItsReceiverWithoutWaitingForBluetoothLookup() = runTest {
        val snapshot = PhoneIdentitySnapshot()
        val selection = { SavedPhoneMac.Selection(null, 0) }
        val entered = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val rfcomm = async {
            snapshot.pinForReceiver(confirmed.receiver, selection, { entered.complete(Unit); finish.await(); a }, { b }) { null }
        }
        entered.await()
        val wifi = snapshot.pinWithoutLookup(confirmed.receiver, selection, { b }) { null }
        assertEquals(b, wifi.address)
        finish.complete(Unit)
        assertSame(wifi, rfcomm.await())
        val other = snapshot.pinWithoutLookup(second.receiver, selection, { error("shared hardware lookup completed") }) { null }
        assertEquals(a, other.address)
        assertFalse(snapshot.withReceiverIdentity(second.receiver, wifi) { fail("wrong receiver pin"); true })
    }

    @Test fun missingProviderOrReservedResultUsesTheSamePersistedFallback() = runTest {
        for (provider in listOf<suspend () -> String?>({ null }, { "02:00:00:00:00:00" }, { throw IllegalStateException() })) {
            val snapshot = PhoneIdentitySnapshot()
            assertEquals(b, snapshot.resolve(null, provider) { b })
            assertEquals(b, snapshot.resolve(null, { a }) { b })
        }
    }

    @Test fun receiverHardwareLookupReportsTheObservedAddressWithItsSettingsRevision() = runTest {
        val reported = mutableListOf<Pair<Long, String>>()
        val snapshot = PhoneIdentitySnapshot(rememberId85HardwareMac = { ticket, mac -> reported += ticket to mac })
        val identity = snapshot.pinForReceiver(confirmed.receiver, { SavedPhoneMac.Selection(null, 7) }, { a }, { b }) { null }
        assertEquals(a, identity.address)
        assertEquals(listOf(7L to a), reported)
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test fun generatedReceiverPinUsesBoundedControllerLookupAndKeepsTheOriginalOnTimeout() = runTest {
        val expired = mutableListOf<Long>()
        val snapshot = PhoneIdentitySnapshot(nowMillis = { testScheduler.currentTime }, onBudgetExpired = { expired += it })
        val record = confirmed.copy(source = PhoneMacSource.GENERATED)
        val selection = { SavedPhoneMac.Selection(second.address, 0, source = PhoneMacSource.GENERATED) }
        assertNull(snapshot.prefetchForId85(selection) { delay(650); null })
        val timedOut = snapshot.pinForReceiver(record.receiver, selection, { delay(1_500); a }, { second.address }) { record }
        assertEquals(2_000L, testScheduler.currentTime)
        assertEquals(listOf(2_000L), expired)
        assertEquals(record.address, timedOut.address)
        assertEquals(PhoneMacSource.GENERATED, timedOut.source)
        assertFalse(timedOut.controllerMatched)
        snapshot.invalidate()
        val corrected = snapshot.pinForReceiver(record.receiver, selection, { a }, { second.address }) { record }
        assertEquals(a, corrected.address)
        assertEquals(PhoneMacSource.HARDWARE, corrected.source)
        assertTrue(corrected.controllerMatched)
        assertSame(corrected, snapshot.pinWithoutLookup(record.receiver, selection, { second.address }) { record })
    }

    @Test fun firstWifiPublicationDefersLateControllerEvidenceUntilTheNextRound() = runTest {
        var observed: String? = null
        val snapshot = PhoneIdentitySnapshot(readId85HardwareMac = { observed }, rememberId85HardwareMac = { _, mac -> observed = mac })
        val record = confirmed.copy(source = PhoneMacSource.GENERATED)
        val select = { SavedPhoneMac.Selection(b, 0, source = PhoneMacSource.GENERATED) }
        val entered = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val standby = async { snapshot.prefetchForId85(select) { entered.complete(Unit); finish.await(); a } }
        entered.await()
        val wifi = snapshot.pinWithoutLookup(record.receiver, select, { second.address }) { record }
        assertEquals(b, wifi.address)
        finish.complete(Unit)
        assertEquals(a, standby.await())
        assertEquals(a, observed)
        assertSame(wifi, snapshot.pinForReceiver(record.receiver, select, { error("already published") }, { second.address }) { record })
        snapshot.invalidate()
        val corrected = snapshot.pinWithoutLookup(record.receiver, select, { second.address }) { record }
        assertEquals(a, corrected.address)
        assertTrue(corrected.controllerMatched)
    }

    @Test fun historicalManualAndControllerMatchedConfirmationsKeepTheirProvenance() = runTest {
        val snapshot = PhoneIdentitySnapshot(readId85HardwareMac = { a })
        val auto = { SavedPhoneMac.Selection(second.address, 0, source = PhoneMacSource.GENERATED) }
        for (record in listOf(confirmed, confirmed.copy(source = PhoneMacSource.GENERATED, controllerMatched = true))) {
            val kept = snapshot.pinForReceiver(record.receiver, auto, { error("existing confirmation") }, { b }) { record }
            assertEquals(b, kept.address) // History may coincide with the stable device ID.
            assertEquals(record.source, kept.source)
            assertEquals(record.controllerMatched, kept.controllerMatched)
            snapshot.invalidate()
        }
        val manual = { SavedPhoneMac.Selection(second.address, 1, source = PhoneMacSource.EXPLICIT) }
        val selected = snapshot.pinForReceiver(confirmed.receiver, manual, { error("manual priority") }, { b }) { confirmed }
        assertEquals(second.address, selected.address)
        assertEquals(PhoneMacSource.EXPLICIT, selected.source)
        assertFalse(selected.controllerMatched)
    }

    @Test fun clearingAnExplicitOverrideRevokesItsCarConfirmationOnTheNextConnection() = runTest {
        for (controller in listOf(a, null)) {
            var preference: String? = b
            val settings = SavedPhoneMac({ preference }, { preference = it })
            val snapshot = PhoneIdentitySnapshot()
            val manual = snapshot.pinForReceiver(confirmed.receiver, settings::selection,
                { error("manual selection is available") }, { second.address }) { null }
            val record = confirmed.copy(address = manual.address, source = manual.source)
            assertEquals(PhoneMacSource.EXPLICIT, record.source)
            settings.edit(null)
            assertSame(manual, snapshot.pinWithoutLookup(confirmed.receiver, settings::selection, { second.address }) { record })
            snapshot.invalidate()
            val next = snapshot.pinForReceiver(confirmed.receiver, settings::selection, { controller }, { second.address }) { record }
            assertEquals(controller ?: second.address, next.address)
            assertEquals(if (controller != null) PhoneMacSource.HARDWARE else PhoneMacSource.GENERATED, next.source)
            assertNull(next.confirmedReceiver)
        }
    }

    @Test fun unknownTargetAndVerifiedReceiversKeepIndependentPins() = runTest {
        val snapshot = PhoneIdentitySnapshot(readId85HardwareMac = { a })
        val select = { SavedPhoneMac.Selection(b, 0, source = PhoneMacSource.GENERATED) }
        val unknown = snapshot.pinForReceiver(null, select, { error("trusted hardware cached") }, { b }) { null }
        assertEquals(a, unknown.address)
        assertSame(unknown, snapshot.pinWithoutLookup(null, select, { b }, id85 = true) { null })
        val car = snapshot.pinWithoutLookup(confirmed.receiver, select, { b }) { confirmed }
        assertEquals(b, car.address)
        assertSame(car, snapshot.pinForReceiver(confirmed.receiver, select, { error("already pinned") }, { b }) { confirmed })
    }

    @Test fun legacySharedIdentityRetainsItsOriginalPriorityWhileControllerMatchIsMeasuredSeparately() = runTest {
        val snapshot = PhoneIdentitySnapshot(readId85HardwareMac = { a })
        val oldManual = { SavedPhoneMac.Selection(second.address, 0, explicit = true, source = PhoneMacSource.HISTORY) }
        val manual = snapshot.pinWithoutLookup(confirmed.receiver, oldManual, { b }) { confirmed }
        assertEquals(second.address, manual.address)
        assertEquals(PhoneMacSource.HISTORY, manual.source)
        assertFalse(manual.controllerMatched)
        snapshot.invalidate()
        val oldAutomatic = { SavedPhoneMac.Selection(a, 0, explicit = false, source = PhoneMacSource.HISTORY) }
        val knownCar = snapshot.pinWithoutLookup(confirmed.receiver, oldAutomatic, { b }) { confirmed }
        assertEquals(b, knownCar.address)
        val newCar = snapshot.pinWithoutLookup(second.receiver, oldAutomatic, { b }) { null }
        assertEquals(PhoneMacSource.HISTORY, newCar.source)
        assertTrue(newCar.controllerMatched)
    }

    @Test fun rfcommHandoffCarriesOnlyTheSocketWhoseIdentityWasAlreadyPublished() = runTest {
        val snapshot = PhoneIdentitySnapshot()
        val empty = { SavedPhoneMac.Selection(null, 0) }
        val adopted = snapshot.pinWithoutLookup(confirmed.receiver, empty, { b }) { confirmed }
        val previous = snapshot.pinWithoutLookup(second.receiver, empty, { b }) { second }
        snapshot.invalidateForRfcomm(confirmed.receiver.lowercase())
        assertTrue(snapshot.withReceiverIdentity(confirmed.receiver, adopted) { true })
        assertFalse(snapshot.withReceiverIdentity(second.receiver, previous) { true })
        val manual = { SavedPhoneMac.Selection(a, 1) }
        assertSame(adopted, snapshot.pinWithoutLookup(confirmed.receiver, manual, { b }) { null })
        assertEquals(a, snapshot.pinWithoutLookup(second.receiver, manual, { b }) { null }.address)
        snapshot.invalidate()
        assertEquals(a, snapshot.pinWithoutLookup(confirmed.receiver, manual, { b }) { null }.address)
    }

    @Test fun forgottenOrEditedRoundCannotRememberItsHardwareObservation() = runTest {
        for (invalidate in listOf(false, true)) {
            var observed: String? = null
            val snapshot = PhoneIdentitySnapshot(rememberId85HardwareMac = { _, mac -> observed = mac })
            val settings = SavedPhoneMac({ null }, {})
            val entered = CompletableDeferred<Unit>()
            val finish = CompletableDeferred<Unit>()
            val standby = async {
                try {
                    snapshot.prefetchForId85(settings::selection) { entered.complete(Unit); finish.await(); a }
                } catch (_: CancellationException) { null }
            }
            entered.await()
            if (invalidate) snapshot.invalidate() else settings.edit(null)
            finish.complete(Unit)
            assertNull(standby.await())
            assertNull(observed)
            assertEquals(b, snapshot.pinWithoutLookup(confirmed.receiver, settings::selection, { b }) { null }.address)
        }
    }

    @Test fun manualChangeBeforeFirstUseWinsButCannotSplitActiveTransports() = runTest {
        val snapshot = PhoneIdentitySnapshot()
        assertEquals(a, snapshot.prefetchAddress(null) { a })
        assertEquals(b, snapshot.resolve(b, { error("manual should win") }) { a })
        assertEquals(b, snapshot.resolve(a, { a }) { b })
        snapshot.invalidate()
        assertEquals(a, snapshot.resolve(a, { b }) { b })
    }

    @Test fun failedPrefetchRetriesOnceForRacingHandshakeAndAirplay() = runTest {
        for (liveValue in listOf(a, null)) {
            val snapshot = PhoneIdentitySnapshot()
            assertNull(snapshot.prefetchAddress(null) { null })
            var queries = 0
            val query: suspend () -> String? = { queries++; delay(10); liveValue }
            val bluetooth = async { snapshot.resolve(null, query) { b } }
            val airplay = async { snapshot.resolve(null, query) { b } }
            assertEquals(liveValue ?: b, bluetooth.await())
            assertEquals(bluetooth.await(), airplay.await())
            assertEquals(liveValue ?: b, snapshot.prefetchAddress(null) { a })
            assertEquals(1, queries)
        }
    }

    @Test fun cachedRealAddressPromotesWithoutRequeryAndUsedFallbackLastsUntilReset() = runTest {
        val snapshot = PhoneIdentitySnapshot()
        assertEquals(a, snapshot.prefetchAddress(null) { a })
        assertEquals(a, snapshot.resolve(null, { fail("unexpected lookup"); null }) { b })
        snapshot.invalidate()
        assertEquals(b, snapshot.resolve(null, { null }) { b }) // Bluetooth handshake already selected it.
        assertEquals(b, snapshot.resolve(null, { a }) { b })
        snapshot.invalidate()
        assertEquals(a, snapshot.resolve(null, { a }) { b })
    }

    @Test fun invalidatedInFlightQueryCannotPublishIntoTheNextLifecycle() = runTest {
        val snapshot = PhoneIdentitySnapshot()
        val entered = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val old = async {
            try { snapshot.resolve(null, { entered.complete(Unit); finish.await(); a }) { b }; false }
            catch (_: CancellationException) { true }
        }
        entered.await(); snapshot.invalidate(); finish.complete(Unit)
        assertTrue(old.await())
        assertEquals(b, snapshot.resolve(null, { b }) { a })
    }
}
