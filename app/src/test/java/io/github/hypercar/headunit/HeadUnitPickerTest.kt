package io.github.hypercar.headunit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HeadUnitPickerTest {
    @Test fun cloudriveIsPassiveAndKeepsBluetoothAudioEvenWithAnOldOverride() {
        val groups = HeadUnitPicker.groups(HeadUnitProfiles.builtin.reversed())
        val group = groups[groups.indexOfFirst { it.id == "brand:cadillac" } + 1]
        assertEquals("brand:chery", group.id)
        val chery = group.profiles.single()
        assertEquals("chery", chery.badgeKey)
        assertEquals(HeadUnitProfiles.CHERY_H3_ID, chery.id)
        val policy = chery.copy(allowOutboundIap2 = true, dropProfilesBeforeIap2 = true,
            dialOnCarBluetoothLink = true, requireAirplayActivation = false).connectionPolicy()
        assertFalse(policy.allowOutboundIap2 || policy.usesLinkedDial || policy.dropProfilesBeforeIap2)
        assertTrue(policy.skipBluetoothHandoff && policy.airplayAudioEnabled)
        assertTrue(policy.requireAirplayActivation && !policy.requireFreshCtrlInvite)
        assertFalse(HeadUnitProfiles.GENERIC.skipBluetoothHandoff)
    }

    @Test fun browserIsAnIndependentTopLevelTargetRightAfterDesktopReceivers() {
        for (catalog in listOf(HeadUnitProfiles.builtin, HeadUnitProfiles.builtin.reversed(), emptyList())) {
            val groups = HeadUnitPicker.groups(catalog)
            val browser = groups.single { it.id == HeadUnitPicker.BROWSER_BADGE }
            assertEquals("浏览器投屏", browser.label)
            assertTrue(browser.profiles.isEmpty() && browser.electricVehicles.isEmpty())
            val desktop = groups.indexOfFirst { it.id == HeadUnitCategory.RECEIVER.key }
            if (catalog.isEmpty()) assertEquals(-1, desktop)
            else {
                assertTrue(desktop >= 0)
                assertEquals(listOf(HeadUnitProfiles.WINPLAY), groups[desktop].profiles)
                assertEquals(browser, groups[desktop + 1])
            }
        }
    }

    @Test fun browserSearchIsSeparateFromDesktopReceivers() {
        assertTrue(HeadUnitPicker.search(HeadUnitProfiles.builtin, "浏览器投屏").isEmpty())
        for (term in listOf("浏览器投屏", "browser", "Edge", "Chrome", "webcast")) {
            assertTrue(term, HeadUnitPicker.browserMatches(term))
        }
        assertFalse(HeadUnitPicker.browserMatches("桌面接收端"))
        assertFalse(HeadUnitPicker.browserMatches("Desktop receivers"))
        assertFalse(HeadUnitPicker.browserMatches("WinPlay"))
        assertFalse(HeadUnitPicker.browserMatches("雅迪"))
    }

    @Test fun lincolnFollowsToyotaAndUsesReceiverInitiatedCarPlay() {
        val profiles = HeadUnitProfiles.builtin
        val groups = HeadUnitPicker.groups(profiles)
        val motorcycle = groups.indexOfFirst { it.id == HeadUnitCategory.MOTORCYCLE.key }
        val order = listOf("brand:toyota", "brand:lincoln", "brand:honda", "brand:hyundai", "brand:cadillac", "brand:chery", "brand:lantonda")
        assertEquals(order, groups.subList(motorcycle - order.size, motorcycle).map { it.id })
        val lincoln = groups.single { it.id == "brand:lincoln" }.profiles.single { it.id == "lincoln_generic" }
        assertEquals("lincoln_generic", lincoln.id)
        assertEquals(listOf(lincoln), HeadUnitPicker.search(profiles, "Lincoln Nautilus SYNC4"))
        assertEquals(listOf(lincoln), HeadUnitPicker.search(profiles, "林肯 航海家"))
        assertFalse(lincoln.allowOutboundIap2)
        assertFalse(lincoln.dropProfilesBeforeIap2)
        assertFalse(lincoln.openEaSessions)
        assertTrue(lincoln.requireAirplayActivation)
        assertFalse(lincoln.requireFreshCtrlInvite)
        assertTrue(lincoln.sendCarPlayAvailability)
        assertTrue(lincoln.sendTransportIdentifier)
        val toyota = groups.single { it.id == "brand:toyota" }.profiles.single()
        assertEquals(listOf(toyota), HeadUnitPicker.search(profiles, "丰田 威兰达 航盛"))
        assertTrue(toyota.connectionPolicy().requireAirplayActivation)
        val generic = HeadUnitProfiles.GENERIC
        assertEquals(generic.connectionPolicy(), toyota.connectionPolicy().copy(id = generic.id, label = generic.label,
            model = generic.model, notes = generic.notes, verified = generic.verified, listing = generic.listing,
            requireAirplayActivation = generic.requireAirplayActivation, pairingHint = generic.pairingHint))
    }

    @Test fun lantondaUsesBluetoothActivationWithoutDroppingAudioProfiles() {
        val profiles = HeadUnitProfiles.builtin
        val groups = HeadUnitPicker.groups(profiles.reversed())
        val t113 = groups.single { it.id == "brand:lantonda" }.profiles.single()
        assertEquals("lantonda", t113.badgeKey)
        assertEquals("brand:chery", groups[groups.indexOfFirst { it.id == "brand:lantonda" } - 1].id)
        for (name in listOf("联安通达", "NFCK", "LATDSRM", "T113_CP", "T113i_DA")) {
            assertEquals(name, listOf(t113), HeadUnitPicker.search(profiles, name))
        }
        val policy = t113.connectionPolicy()
        assertTrue(policy.allowOutboundIap2)
        assertFalse(policy.dropProfilesBeforeIap2)
        assertTrue(policy.requireAirplayActivation)
        assertFalse(policy.openEaSessions)
        assertFalse(policy.sendTransportIdentifier)
        assertEquals("1280x720", policy.touchDisplay)
    }

    @Test fun cadillacUsesItsOwnBrandAndDialsWithBluetoothProfilesIntact() {
        val profiles = HeadUnitProfiles.builtin
        val cadillac = HeadUnitPicker.groups(profiles).single { it.id == "brand:cadillac" }.profiles.single()
        assertEquals("gm_cadillac", cadillac.id)
        assertEquals("cadillac", cadillac.badgeKey)
        assertEquals(listOf(cadillac), HeadUnitPicker.search(profiles, "凯迪拉克 CT4"))
        assertEquals(listOf(cadillac), HeadUnitPicker.search(profiles, "GM Cinemo myCadillac"))
        val policy = cadillac.connectionPolicy()
        assertTrue(policy.allowOutboundIap2)
        assertFalse(policy.dropProfilesBeforeIap2)
        assertTrue(policy.requireAirplayActivation)
        assertFalse(policy.requireFreshCtrlInvite)
        assertFalse(policy.advertiseOnCurrentWifi)
        assertFalse(policy.useScreenResourceLifecycle)
        assertEquals(listOf(7000), policy.fallbackAirplayPorts)
        assertEquals("1280x720", policy.touchDisplay)
        assertFalse(policy.verified)
    }

    @Test fun hondaGenericKeepsItsBadgeAndTransportAndIsSearchableByTheReferenceModel() {
        val profiles = HeadUnitProfiles.builtin
        val honda = HeadUnitPicker.groups(profiles).single { it.id == "brand:honda" }.profiles.single()
        assertEquals("honda_hft1", honda.id)
        assertEquals("honda", honda.badgeKey)
        assertEquals(listOf(honda), HeadUnitPicker.search(profiles, "本田通用"))
        assertEquals(listOf(honda), HeadUnitPicker.search(profiles, "本田 HFT1"))
        assertEquals(listOf(honda), HeadUnitPicker.search(profiles, "Honda Alpine 8A250-30A"))
        assertFalse(honda.verified)
        val generic = HeadUnitProfiles.GENERIC
        assertEquals(generic.protocolProfileId, honda.protocolProfileId)
        assertEquals(generic.connectionPolicy(), honda.connectionPolicy().copy(id = generic.id,
            label = generic.label, model = generic.model, notes = generic.notes, verified = generic.verified,
            listing = generic.listing, minVersionCode = generic.minVersionCode))
    }

    @Test fun hyundaiCcncFollowsHondaWithItsOwnBrandAndExperimentalPolicy() {
        val profiles = HeadUnitProfiles.builtin
        val groups = HeadUnitPicker.groups(profiles)
        val hondaIndex = groups.indexOfFirst { it.id == "brand:honda" }
        val hyundaiGroup = groups[hondaIndex + 1]
        assertEquals("brand:hyundai", hyundaiGroup.id)
        val hyundai = hyundaiGroup.profiles.single()
        assertEquals("hyundai_ccnc", hyundai.id)
        assertEquals("hyundai", hyundai.badgeKey)
        assertEquals(listOf(hyundai), HeadUnitPicker.search(profiles, "现代 IONIQ 5 N"))
        assertEquals(listOf(hyundai), HeadUnitPicker.search(profiles, "Hyundai Mobis ccNC"))
        assertEquals(listOf(hyundai), HeadUnitPicker.search(profiles, "NE1KNAS"))
        val policy = hyundai.connectionPolicy()
        assertTrue(policy.allowOutboundIap2)
        assertFalse(policy.dropProfilesBeforeIap2)
        assertFalse(policy.openEaSessions)
        assertTrue(policy.sendCarPlayAvailability)
        assertTrue(policy.sendTransportIdentifier)
        assertTrue(policy.replyPowerUpdates)
        assertTrue(policy.requireAirplayActivation)
        assertFalse(policy.requireFreshCtrlInvite)
        assertFalse(policy.advertiseOnCurrentWifi)
        assertTrue(policy.useScreenResourceLifecycle)
        assertEquals(listOf(7000), policy.fallbackAirplayPorts)
        assertEquals(null, policy.touchDisplay)
        assertFalse(policy.verified)
    }

    @Test fun electricVehicleCategoryFollowsMotorcycleAndHasNoCarPlayProfiles() {
        val groups = HeadUnitPicker.groups(HeadUnitProfiles.builtin)
        val motorcycle = groups.indexOfFirst { it.id == HeadUnitCategory.MOTORCYCLE.key }
        assertTrue(motorcycle >= 0)
        val electric = groups[motorcycle + 1]
        assertEquals(HeadUnitPicker.ELECTRIC_VEHICLE_GROUP, electric.id)
        assertTrue(electric.profiles.isEmpty())
        assertEquals(listOf(ElectricVehicleProfile.Yadea), electric.electricVehicles)
    }

    @Test fun searchListsYadeaSeparatelyFromCarPlayProfiles() {
        assertEquals(listOf(ElectricVehicleProfile.Yadea), HeadUnitPicker.electricVehicles("电动车 雅迪"))
        assertTrue(HeadUnitPicker.electricVehicles("宝马").isEmpty())
        assertTrue(HeadUnitPicker.search(HeadUnitProfiles.builtin, "雅迪").isEmpty())
    }

    @Test fun groupsByBrandAndKeepsSpecialCategoriesSeparate() {
        val groups = HeadUnitPicker.groups(HeadUnitProfiles.builtin).associateBy { it.label }
        assertEquals(setOf("bmw_id85", "bmw_id6", "bmw_id9"),
            groups.getValue("宝马 BMW").profiles.map { it.id }.toSet())
        assertEquals(listOf(HeadUnitProfiles.MOTORCYCLE), groups.getValue("摩托车").profiles)
        assertEquals(listOf(HeadUnitProfiles.GENERIC, HeadUnitProfiles.WIRELESS_BOX, HeadUnitProfiles.ZHIDUOJING_AIBOX),
            groups.getValue("通用").profiles)
        assertEquals(listOf(HeadUnitProfiles.WINPLAY), groups.getValue("桌面接收端").profiles)
    }

    @Test fun searchUsesModelAliasesAndPlatformWithoutDuplicatingProfiles() {
        val profiles = HeadUnitProfiles.builtin
        assertEquals(listOf(HeadUnitProfiles.AUDI_HCP3), HeadUnitPicker.search(profiles, "奥迪 A5L"))
        assertEquals(listOf(HeadUnitProfiles.AUDI_HCP3), HeadUnitPicker.search(profiles, "CARIAD"))
        assertFalse(HeadUnitProfiles.AUDI_HCP3.verified)
        assertTrue(HeadUnitProfiles.AUDI_MIB3.openEaSessions)
        assertFalse(HeadUnitProfiles.AUDI_MIB3.preserveAudioAfterRfcomm)
        assertEquals(listOf(HeadUnitProfiles.VOLKSWAGEN), HeadUnitPicker.search(profiles, "大众 帕萨特2025"))
        assertEquals(listOf(HeadUnitProfiles.VOLKSWAGEN), HeadUnitPicker.search(profiles, "ID.7"))
        assertEquals(listOf(HeadUnitProfiles.BMW_ID85), HeadUnitPicker.search(profiles, "ID7"))
        assertEquals(listOf(HeadUnitProfiles.BMW_ID85), HeadUnitPicker.search(profiles, "MGU55"))
        assertEquals(listOf(HeadUnitProfiles.BMW_ID6), HeadUnitPicker.search(profiles, "宝马 nbt evo"))
        assertEquals(listOf(HeadUnitProfiles.BMW_ID9), HeadUnitPicker.search(profiles, "IDC23"))
        for (term in listOf("无线盒子", "CarPlayBox", "无线 CarPlay Box")) {
            assertEquals(term, listOf(HeadUnitProfiles.WIRELESS_BOX), HeadUnitPicker.search(profiles, term))
        }
        for (term in listOf("智多鲸", "AIBox-BT", "ZhiduoJing")) {
            assertEquals(term, listOf(HeadUnitProfiles.ZHIDUOJING_AIBOX), HeadUnitPicker.search(profiles, term))
        }
        assertEquals(listOf(HeadUnitProfiles.MOTORCYCLE), HeadUnitPicker.search(profiles, "突破者 m2pro"))
    }

    @Test fun citroenIsListedUnderItsBrandAndSearchableByTheC5XSample() {
        val profiles = HeadUnitProfiles.builtin
        val group = HeadUnitPicker.groups(profiles).single { it.id == "brand:citroen" }
        val profile = group.profiles.single { it.id == "citroen_generic" }
        val visteon = group.profiles.single { it.id == "citroen_visteon" }
        assertEquals("雪铁龙 Citroën", group.label)
        for (query in listOf("Crony 1.2", "Citroen Visteon", "CITROEN_CAR")) {
            assertEquals(query, listOf(visteon), HeadUnitPicker.search(profiles, query))
        }
        for (query in listOf("凡尔赛 C5 X", "Citroen C5X", "Marelli", "CARLINE_1")) {
            assertEquals(query, listOf(profile), HeadUnitPicker.search(profiles, query))
        }
    }

    @Test fun groupingUsesRemoteMetadataButSearchOnlySeesEligibleEntries() {
        val snapshot = RemoteProfiles.parseSnapshot("""{"_schema":13,"profiles":[
            {"id":"ford_one","label":"SYNC 4","category":"car","brandId":"ford","brandName":"福特 Ford",
             "vehicleModels":["蒙迪欧"],"aliases":["Mondeo"],"platformName":"SYNC 4"},
            {"id":"unspecified","label":"Custom"},
            {"id":"bmw_id85","label":"BMW 控制器"}
        ],"versionedProfiles":[
            {"id":"ford_two","label":"Future","brandId":"ford","brandName":"福特 Ford","minVersionCode":10717}
        ]}""")
        val old = RemoteProfiles.mergeCatalog(HeadUnitProfiles.builtin, snapshot, 10716)
        val groups = HeadUnitPicker.groups(old.profiles).associateBy { it.label }
        val ford = groups.getValue("福特 Ford").profiles.single()
        assertEquals("ford_one", ford.id)
        assertEquals(listOf(ford), HeadUnitPicker.search(old.profiles, "ford mondeo"))
        assertEquals(listOf("unspecified"), groups.getValue("未分类").profiles.map { it.id })
        assertTrue(groups.getValue("宝马 BMW").profiles.any { it.label == "BMW 控制器" })
        assertFalse(groups.getValue("福特 Ford").profiles.any { it.id == "ford_two" })
        assertTrue(HeadUnitPicker.search(old.profiles, "Future").isEmpty())
        assertEquals(listOf(ford), RemoteProfiles.parse(RemoteProfiles.encode(listOf(ford))))
    }
}
