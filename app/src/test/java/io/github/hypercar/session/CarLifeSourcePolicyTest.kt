package io.github.hypercar.session

import io.github.hypercar.headunit.HeadUnitProfile
import io.github.hypercar.headunit.HeadUnitProfiles
import io.github.hypercar.settings.CarWithDisplay
import org.junit.Assert.*
import org.junit.Test

class CarLifeSourcePolicyTest {
    @Test fun samsungAudioDiagnosticsAreLimitedToSystemCarLife() {
        assertTrue(CarLifeSourcePolicy.samsungAudioDiagnostics("system_carlife", "Samsung"))
        assertFalse(CarLifeSourcePolicy.samsungAudioDiagnostics("system_carlife", "HONOR"))
        for (source in listOf("carwith", "car_ui", "car_plus")) {
            assertFalse(CarLifeSourcePolicy.samsungAudioDiagnostics(source, "samsung"))
        }
    }

    @Test fun carPlusWechatRequiresOptInAndBmwKeysRequireTheRealProfile() {
        val oppo = CarWithSourceProvider.Oppo
        val id = HeadUnitProfiles.BMW_ID85.id
        for (source in listOf("carwith", "car_ui", "system_carlife")) {
            for (provider in listOf(oppo, CarWithSourceProvider.Xiaomi, null)) {
                val carPlus = source == "carwith" && provider == oppo
                assertEquals(carPlus, CarLifeSourcePolicy.carPlusWechat(source, provider, 36, true, true, true))
                assertEquals(carPlus, CarLifeSourcePolicy.bmwPhoneKeys(source, provider, id, true))
            }
        }
        assertTrue(CarLifeSourcePolicy.carPlusWechat("carwith", oppo, 37, true, true, true))
        assertFalse(CarLifeSourcePolicy.carPlusWechat("carwith", oppo, 35, true, true, true))
        assertFalse(CarLifeSourcePolicy.carPlusWechat("carwith", oppo, 36, false, true, true))
        assertFalse(CarLifeSourcePolicy.carPlusWechat("carwith", oppo, 36, true, false, true))
        assertFalse(CarLifeSourcePolicy.carPlusWechat("carwith", oppo, 36, true, true, false))
        assertFalse(CarLifeSourcePolicy.bmwPhoneKeys("carwith", oppo, id, false))
        for (profile in listOf(HeadUnitProfiles.BMW_ID6, HeadUnitProfiles.BMW_ID9, HeadUnitProfiles.MOTORCYCLE))
            assertFalse(CarLifeSourcePolicy.bmwPhoneKeys("carwith", oppo, profile.id, true))
    }

    @Test fun roundedHudTripRequiresActualId85AndSystemCarLife() {
        assertTrue(CarLifeSourcePolicy.roundedHudTrip("system_carlife", HeadUnitProfiles.BMW_ID85))
        for (profile in listOf(HeadUnitProfiles.MOTORCYCLE, HeadUnitProfiles.BMW_ID6, HeadUnitProfiles.BMW_ID9))
            assertFalse(CarLifeSourcePolicy.roundedHudTrip("system_carlife", profile))
        for (source in listOf("carwith", "car_ui"))
            assertFalse(CarLifeSourcePolicy.roundedHudTrip(source, HeadUnitProfiles.BMW_ID85))
    }


    @Test fun xiaomiCallsDefaultOnAndAreScopedToProviderAndProfile() {
        val xiaomi = CarWithSourceProvider.Xiaomi
        val oppo = CarWithSourceProvider.Oppo
        assertTrue(CarLifeSourcePolicy.allowsCallAudio("carwith", false, true, xiaomi))
        val prefs = mapOf(CarLifeSourcePolicy.xiaomiCallKey("generic") to false)
        fun calls(profile: String, provider: CarWithSourceProvider?, source: String = "carwith") =
            CarLifeSourcePolicy.allowsCallAudio(source, true, true, provider,
                prefs[CarLifeSourcePolicy.carPlusCallKey(profile)] ?: true,
                prefs[CarLifeSourcePolicy.xiaomiCallKey(profile)] ?: true)
        assertFalse(calls("generic", xiaomi))
        assertTrue(calls("bmw_id85", xiaomi))
        assertTrue(calls("generic", oppo))
        assertTrue(calls("generic", null))
        assertTrue(calls("generic", xiaomi, "system_carlife"))
        assertFalse(calls("generic", xiaomi, "car_ui"))
        assertTrue(CarLifeSourcePolicy.allowsCallAudio("carwith", false, true, xiaomi, carPlusCalls = false))
    }

    @Test fun onlyGatewayTrackSkipsBypassThePhonePlayer() {
        for (source in listOf("carwith", "system_carlife", "car_ui", "other")) {
            for (usage in listOf(0xb5, 0xb6, 0xcd, 0xb0, 0xb1, 0xb3, 0xb4, 0xcf, 0xb0020, 0x100b5)) {
                assertEquals("$source/$usage", source in listOf("carwith", "system_carlife") &&
                    usage in listOf(0xb5, 0xb6), CarLifeSourcePolicy.nativeTrackKey(source, usage))
            }
        }
    }

    @Test fun carPlusCallSwitchDoesNotChangeOtherSourcesOrMicrophonePolicy() {
        fun enabled(source: String, provider: CarWithSourceProvider?, system: Boolean = false) =
            CarLifeSourcePolicy.allowsCallAudio(source, system, true, provider, carPlusCalls = false)
        assertFalse(enabled("carwith", CarWithSourceProvider.Oppo, true))
        assertTrue(CarLifeSourcePolicy.allowsCallAudio("carwith", false, true, CarWithSourceProvider.Oppo))
        assertTrue(enabled("carwith", CarWithSourceProvider.Xiaomi))
        assertTrue(enabled("system_carlife", CarWithSourceProvider.Oppo, true))
        assertFalse(enabled("system_carlife", CarWithSourceProvider.Oppo))
        assertFalse(enabled("car_ui", null, true))
    }

    @Test fun carPlusDisabledForOneProfileDoesNotDisableAnotherProfile() {
        val prefs = mapOf(CarLifeSourcePolicy.carPlusCallKey("bmw_id85") to false)
        fun enabled(profile: String) = CarLifeSourcePolicy.allowsCallAudio("carwith", false, true,
            CarWithSourceProvider.Oppo, prefs[CarLifeSourcePolicy.carPlusCallKey(profile)] ?: true)
        assertFalse(enabled("bmw_id85"))
        assertTrue(enabled("bmw_id9"))
    }

    @Test fun receiverThemeOnlyTargetsXiaomiAndTheSystemCarLifeEngine() {
        assertTrue(CarLifeSourcePolicy.receiverTheme("carwith", CarWithSourceProvider.Xiaomi))
        assertTrue(CarLifeSourcePolicy.receiverTheme("system_carlife", null))
        assertFalse(CarLifeSourcePolicy.receiverTheme("carwith", CarWithSourceProvider.Oppo))
        assertFalse(CarLifeSourcePolicy.receiverTheme("carwith", null))
        assertFalse(CarLifeSourcePolicy.receiverTheme("car_ui", CarWithSourceProvider.Xiaomi))
    }

    @Test fun mapNeedsTheSelectedSourceItsOwnSettingAndShizuku() {
        val vendor = CarWithSourceProvider.Xiaomi
        val pkg = "com.baidu.carlife.vivo"
        for (source in listOf("carwith", "system_carlife", "car_ui")) {
            for (enabled in listOf(false, true)) for (ready in listOf(false, true)) {
                val gate = CarWithEntryGate {}
                val candidate = CarLifeSourcePolicy.instrumentMapCandidate(source, vendor, pkg, enabled)
                gate.begin(1, vendor, candidate)
                val owner = gate.mapAccess(1, enabled) { if (ready) this else null }?.owner
                val expected = when (source) {
                    "carwith" -> vendor.packageName
                    "system_carlife" -> pkg
                    else -> null
                }
                assertEquals(if (enabled && ready) expected else null, owner)
                assertEquals(source != "car_ui", CarLifeSourcePolicy.allowsLinkTrip(source))
            }
        }
        assertNull(CarLifeSourcePolicy.instrumentMapCandidate("system_carlife", vendor, vendor.packageName, true))
        assertNull(CarLifeSourcePolicy.instrumentMapCandidate("system_carlife", null, null, true))
        assertNull(CarLifeSourcePolicy.instrumentMapCandidate("carwith", null, pkg, true))
    }

    @Test fun onlyNativeCarWithAndCarPlusCanOfferTheirPrivateInstrumentMap() {
        assertTrue(CarLifeSourcePolicy.allowsInstrumentMap("carwith", CarWithSourceProvider.Xiaomi))
        assertTrue(CarLifeSourcePolicy.allowsInstrumentMap("carwith", CarWithSourceProvider.Oppo))
        assertFalse(CarLifeSourcePolicy.allowsInstrumentMap("system_carlife", CarWithSourceProvider.Oppo))
        assertFalse(CarLifeSourcePolicy.allowsInstrumentMap("car_ui", CarWithSourceProvider.Oppo))
        assertFalse(CarLifeSourcePolicy.allowsInstrumentMap("carwith", null))
        assertFalse(CarLifeSourcePolicy.allowsInstrumentMap("system_carlife", CarWithSourceProvider.Xiaomi))
        assertFalse(CarLifeSourcePolicy.allowsInstrumentMap("car_ui", CarWithSourceProvider.Xiaomi))
    }

    @Test fun profileFallbackKeepsItsOriginalCarLifeIdentityWhenTheDisplayLanguageChanges() {
        val mac = "AA:BB:CC:DD:EE:FF"
        val row = "$mac|丰田 Toyota|toyota_wildlander|7"
        assertEquals("丰田 Toyota", CarLifeSourcePolicy.huIdentity(mac, null, null, setOf(row))?.name)
    }

    @Test fun id85CanHoldItsReceiversSocketWhileThePhoneSourceStarts() {
        val peer = "20:30:40:50:60:70"
        for (source in listOf("carwith", "system_carlife")) {
            assertTrue(CarLifeSourcePolicy.canPrepareBmwInbound(source, HeadUnitProfiles.BMW_ID85, peer))
            assertFalse(CarLifeSourcePolicy.canPrepareBmwInbound(source, HeadUnitProfiles.BMW_ID85, null))
            assertFalse(CarLifeSourcePolicy.canPrepareBmwInbound(source, HeadUnitProfiles.BMW_ID85, "02:00:00:00:00:00"))
            assertFalse(CarLifeSourcePolicy.canPrepareBmwInbound(source, HeadUnitProfiles.BMW_ID9, peer))
            assertFalse(CarLifeSourcePolicy.canPrepareBmwInbound(source, HeadUnitProfiles.MOTORCYCLE, peer))
        }
        assertTrue(CarLifeSourcePolicy.canPrepareBmwInbound("mirror", HeadUnitProfiles.BMW_ID9, null))
        assertTrue(CarLifeSourcePolicy.canPrepareBmwInbound("mirror", HeadUnitProfiles.MOTORCYCLE, null))
        assertFalse(CarLifeSourcePolicy.canPrepareBmwInbound("mirror", HeadUnitProfiles.GENERIC, peer))
    }

    @Test fun savedCallSettingsNeedLiveAuthorizationButNativeCarWithCallsRemainAvailable() {
        assertFalse(CarLifeSourcePolicy.allowsSelfCallAudio("car_ui", true, shizukuReady = false))
        assertFalse(CarLifeSourcePolicy.allowsCallAudio("system_carlife", true, shizukuReady = false))
        assertTrue(CarLifeSourcePolicy.allowsCallAudio("carwith", false, shizukuReady = false))
    }

    @Test fun systemCallAudioRequiresOptIn() {
        assertTrue(CarLifeSourcePolicy.allowsCallAudio("carwith", false, shizukuReady = true))
        assertTrue(CarLifeSourcePolicy.allowsCallAudio("carwith", true, shizukuReady = true))
        assertFalse(CarLifeSourcePolicy.allowsCallAudio("system_carlife", false, shizukuReady = true))
        assertTrue(CarLifeSourcePolicy.allowsCallAudio("system_carlife", true, shizukuReady = true))
        assertFalse(CarLifeSourcePolicy.allowsCallAudio("car_ui", true, shizukuReady = true))
    }

    @Test fun selfRenderedCallAudioOptInWorksForEveryProfile() {
        assertTrue(CarLifeSourcePolicy.allowsSelfCallAudio("car_ui", true, shizukuReady = true))
        assertFalse(CarLifeSourcePolicy.allowsSelfCallAudio("car_ui", false, shizukuReady = true))
        assertFalse(CarLifeSourcePolicy.allowsSelfCallAudio("carwith", true, shizukuReady = true))
        assertFalse(CarLifeSourcePolicy.allowsSelfCallAudio("system_carlife", true, shizukuReady = true))
    }

    private val first="10:11:12:13:14:15"
    private val second="20:21:22:23:24:25"
    @Test fun onlyCarLifeSourcesUseTheGatewayAndSupplyLinkTrips() {
        for (source in listOf("carwith", "system_carlife")) {
            assertTrue(source, CarLifeSourcePolicy.isGateway(source))
            assertTrue(source, CarLifeSourcePolicy.allowsLinkTrip(source))
        }
        for (source in listOf("car_ui", "dex", "unknown", "")) {
            assertFalse(source, CarLifeSourcePolicy.isGateway(source))
            assertFalse(source, CarLifeSourcePolicy.allowsLinkTrip(source))
        }
    }
    @Test fun liveSystemEngineIsNeverRelaunchedForALateDisplay() {
        assertTrue(CarLifeSourcePolicy.shouldReopen("carwith",false))
        assertTrue(CarLifeSourcePolicy.shouldReopen("carwith",true))
        assertFalse(CarLifeSourcePolicy.shouldReopen("system_carlife",false))
        assertTrue(CarLifeSourcePolicy.shouldReopen("system_carlife",true))
        assertFalse(CarLifeSourcePolicy.shouldReopen("car_ui",true))
    }

    @Test fun missingFirstFrameRecoveryIsLimitedToGenericXiaomiCarWith() {
        val generic = HeadUnitProfiles.GENERIC
        val xiaomi = CarWithSourceProvider.Xiaomi
        assertTrue(CarLifeSourcePolicy.recoverMissingFirstFrame("carwith", generic, xiaomi))
        assertFalse(CarLifeSourcePolicy.recoverMissingFirstFrame("carwith", HeadUnitProfiles.HONDA_HFT1, xiaomi))
        assertFalse(CarLifeSourcePolicy.recoverMissingFirstFrame("carwith", HeadUnitProfiles.BMW_ID85, xiaomi))
        assertFalse(CarLifeSourcePolicy.recoverMissingFirstFrame("carwith", generic, CarWithSourceProvider.Oppo))
        assertFalse(CarLifeSourcePolicy.recoverMissingFirstFrame("system_carlife", generic, xiaomi))
    }

    @Test fun honorWatchdogRequiresId9AndTheSystemEngine() {
        fun enabled(source: String = "system_carlife", profile: HeadUnitProfile = HeadUnitProfiles.BMW_ID9,
                    maker: String = "Honor", engine: String? = HonorCarLifeShortcut.ENGINE) =
            CarLifeSourcePolicy.recoverHonorFirstFrame(source, profile, maker, engine)
        assertTrue(enabled())
        assertFalse(enabled(source = "carwith"))
        assertFalse(enabled(profile = HeadUnitProfiles.BMW_ID85))
        assertFalse(enabled(profile = HeadUnitProfiles.GENERIC))
        assertFalse(enabled(maker = "vivo"))
        assertFalse(enabled(engine = HonorCarLifeShortcut.BAIDU))
        assertFalse(enabled(engine = null))
    }
    @Test fun carWithPrewarmUsesTheReceiverCacheOrTheDefaultCanvas() {
        val manual = 2880 to 900
        assertEquals(2736 to 800, CarLifeSourcePolicy.prewarmSize(false, CarWithDisplay(2736, 800, 60), manual))
        assertEquals(1920 to 1080, CarLifeSourcePolicy.prewarmSize(false, null, manual))
    }

    @Test fun systemCanvasRequiresEvidenceForTheCurrentReceiver() {
        val profile = "bmw_id85"
        val key = "bmw_id85:bt_101112131415"
        assertNull(CarLifeSourcePolicy.systemCanvasKey(profile, null, null, first, null))
        assertNull(CarLifeSourcePolicy.systemCanvasKey(profile, null, first, null, null))
        assertNull(CarLifeSourcePolicy.systemCanvasKey(profile, null, null, null, first))
        assertNull(CarLifeSourcePolicy.systemCanvasKey(profile, second, first, first, first))
        assertNull(CarLifeSourcePolicy.systemCanvasKey(profile, first, first, second, null))
        assertEquals(key, CarLifeSourcePolicy.systemCanvasKey(profile, first, first, null, null))
        assertEquals(key, CarLifeSourcePolicy.systemCanvasKey(profile, null, null, first, first))
    }

    @Test fun actualReceiverWinsWithoutBorrowingAnotherCarsName() {
        val id=CarLifeSourcePolicy.huIdentity(first,second,"Other car",setOf("$first|Current car|1","$second|Other car|2"))!!
        assertEquals(first,id.address)
        assertEquals("Current car",id.name)
    }
    @Test fun selectedTargetWorksBeforeBluetoothIdentification() {
        val id=CarLifeSourcePolicy.huIdentity(null,first.lowercase(),"My car",emptySet())!!
        assertEquals(first,id.address)
        assertEquals("My car",id.name)
    }
    @Test fun unrelatedRecentPairingIsNeverAnIdentityFallback() {
        assertNull(CarLifeSourcePolicy.huIdentity(null,null,null,setOf("$second|Recent car|999")))
        val id=CarLifeSourcePolicy.huIdentity(first,second,"Other car",setOf("$second|Other car|999"))!!
        assertEquals(first,id.name)
    }
    @Test fun invalidTargetDoesNotBecomeAnHuAddress() {
        assertNull(CarLifeSourcePolicy.huIdentity("invalid","00:00:00:00:00:00","Bad",emptySet()))
    }
    @Test fun broadcastAndMaskedReceiverFallBackToAValidTarget() {
        for (invalid in listOf("FF:FF:FF:FF:FF:FF","ff:ff:ff:ff:ff:ff","02:00:00:00:00:00","00:00:00:00:00:00")) {
            assertNull(CarLifeSourcePolicy.huIdentity(invalid,null,null,emptySet()))
            assertEquals(second,CarLifeSourcePolicy.huIdentity(invalid,second,"Target",emptySet())!!.address)
        }
    }
    @Test fun bluetoothAddressUsesOneCanonicalCase() {
        assertEquals("AA:BB:CC:DD:EE:FF",CarLifeSourcePolicy.huIdentity("aa:bb:cc:dd:ee:ff",null,null,emptySet())!!.address)
    }
}
