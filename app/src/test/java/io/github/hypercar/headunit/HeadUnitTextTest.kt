package io.github.hypercar.headunit

import io.github.hypercar.R
import org.junit.Assert.*
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import java.util.Locale
import javax.xml.parsers.DocumentBuilderFactory

class HeadUnitTextTest {
    @Test fun badgeUsesCatalogBrandEvenWhenTheDisplayedModelOmitsIt() {
        val profile = HeadUnitProfiles.builtin.first().copy(id = "mib3_suv", label = "Wildlander",
            listing = HeadUnitListing(brandId = "toyota"))
        assertEquals("toyota", profile.badgeKey)
        assertEquals(profile.badgeKey, profile.copy(label = "丰田威兰达").badgeKey)
        assertEquals(HeadUnitProfiles.MOTORCYCLE_ID,
            HeadUnitProfiles.builtin.first { it.id == HeadUnitProfiles.MOTORCYCLE_ID }.badgeKey)
    }

    private val chinese = Regex("[\\p{IsHan}]")

    private fun language(locale: Locale): ProfileLanguage {
        val folder = if (locale.language == "zh") "values-b+zh+Hans" else "values"
        val file = listOf(File("src/main/res"), File("app/src/main/res"))
            .first { it.isDirectory }.resolve("$folder/profiles_strings.xml")
        val elements = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file).getElementsByTagName("string")
        val values = (0 until elements.length).associate { index ->
            val item = elements.item(index) as Element
            R.string::class.java.getField(item.getAttribute("name")).getInt(null) to item.textContent
        }
        val resourceLocale = Locale.forLanguageTag(values.getValue(R.string.profile_content_language))
        return ProfileLanguage(locale, values::getValue, resourceLocale)
    }

    private val english = language(Locale.US)
    private val simplifiedChinese = language(Locale.SIMPLIFIED_CHINESE)

    @Test fun aftermarketLinuxRecommendationIsVisibleForCurrentAndCachedT113() {
        val current = HeadUnitProfiles.LANTONDA_T113
        val cached = current.copy(model = "NFCK 后装", listing = current.listing.copy(platformName = "T113 / NFCK",
            aliases = listOf("NFCK")), notes = "通过蓝牙获取热点凭据后等待车机邀请。支持 ColorOS Car+ 画面源。")
        for (profile in listOf(current, cached)) {
            val zh = profile.displayText(simplifiedChinese)
            assertTrue(zh.platformName.contains("后装 Linux 主机首选"))
            assertTrue(zh.notes.startsWith("后装 Linux 主机首选"))
            assertTrue(profile.displayText(english).notes.contains("aftermarket Linux"))
            for (query in listOf("Linux", "后装Linux主机", "NFCK")) {
                assertEquals(listOf(profile), HeadUnitPicker.search(listOf(profile), query, listOf(simplifiedChinese)))
            }
        }
        assertTrue(current.matchesCoordinatorProfile(cached))
    }

    @Test fun originalAdapterModelsRemainVisibleWithAnOlderCachedCatalog() {
        val current = HeadUnitProfiles.WIRELESS_BOX
        val cached = current.copy(notes = "适用于连接后黑屏或触摸无响应的无线转接盒。使用 H.264 和实时音频，按盒子上报的屏幕尺寸适配。")
        for (language in listOf(simplifiedChinese, english)) {
            val notes = current.displayText(language).notes
            assertEquals(notes, cached.displayText(language).notes)
            assertTrue(notes.contains("SmartBox") && notes.contains("masnuo") && notes.contains("JYBOX-60"))
        }
    }

    @Test fun allBundledAndPublishedProfilesHaveEnglishDisplayText() {
        val published = listOf(java.io.File("../profiles/headunits.json"), java.io.File("profiles/headunits.json"))
            .first { it.isFile }.readText()
        for (profile in HeadUnitProfiles.builtin + RemoteProfiles.parse(published)) {
            val en = profile.displayText(english)
            val fields = listOf(en.label, en.model, en.notes, en.pairingHint.orEmpty(), en.brandName, en.platformName) + en.vehicleModels
            assertFalse("${profile.id}: $fields", fields.any(chinese::containsMatchIn))
            assertEquals(profile.label, profile.displayText(simplifiedChinese).label)
            assertEquals(profile.notes, profile.displayText(simplifiedChinese).notes)
        }
    }

    @Test fun englishMetadataSurvivesExportAndSearchReturnsTheOriginalProfile() {
        val raw = """[{"id":"local_unit","label":"示例","brandName":"当地品牌","notes":"说明","pairingHint":"",
            "translations":{"en":{"label":"Example","brandName":"Local brand","vehicleModels":["Example GT"]}}}]"""
        val profile = RemoteProfiles.parse(raw).single()
        val en = profile.displayText(english)
        assertEquals("Example", en.label)
        assertEquals("Local brand", en.brandName)
        assertEquals("说明", en.notes)
        assertNull(en.pairingHint)
        assertEquals("示例", profile.label)
        assertSame(profile, HeadUnitPicker.search(listOf(profile), "示例").single())
        assertSame(profile, HeadUnitPicker.search(listOf(profile), "Local Example GT").single())
        assertEquals(profile, RemoteProfiles.parse(RemoteProfiles.encode(listOf(profile))).single())
    }

    @Test fun legacyCacheUsesKnownTranslationsWithoutMaskingCustomText() {
        val cached = RemoteProfiles.parse("""[{"id":"toyota_wildlander","model":"Custom T2"}]""").single()
        val en = cached.displayText(english)
        assertEquals("Toyota", en.label)
        assertEquals("Custom T2", en.model)
        assertEquals("Hangsheng", en.platformName)
        assertTrue(en.pairingHint.orEmpty().contains("8 seconds"))
        assertEquals("toyota_wildlander", cached.protocolProfileId)
        assertEquals("丰田 Toyota", cached.label)
    }

    @Test fun olderPublishedCacheKeepsItsPairingInstructionsInBothLanguages() {
        val hint = "首次要在 iDrive 里把这个设备选成 CarPlay 手机（车机会弹确认）"
        val remote = RemoteProfiles.parse("""[{"id":"bmw_id85","pairingHint":"$hint"}]""")
        val profile = RemoteProfiles.merge(HeadUnitProfiles.builtin, remote, 12).single { it.id == "bmw_id85" }
        assertEquals(hint, profile.displayText(simplifiedChinese).pairingHint)
        assertTrue(profile.displayText(english).pairingHint.orEmpty().contains("CarPlay phone in iDrive"))
    }

    @Test fun regionalTranslationsInheritMissingFieldsFromTheirLanguage() {
        val profile = RemoteProfiles.parse("""[{"id":"regional","label":"汽车","notes":"自定义",
            "translations":{"fr":{"label":"Voiture","brandName":"Marque"},"fr-ca":{"label":"Auto"}}}]""").single()
        val canada = language(Locale.CANADA_FRENCH)
        val display = profile.displayText(canada)
        assertEquals("Auto", display.label)
        assertEquals("Marque", display.brandName)
        assertEquals("自定义", display.notes)
        assertEquals("Voiture", profile.displayText(language(Locale.FRANCE)).label)
        assertEquals(profile, RemoteProfiles.parse(RemoteProfiles.encode(listOf(profile))).single())
        assertSame(profile, HeadUnitPicker.search(listOf(profile), "Voiture").single())
    }

    @Test fun chineseRegionInheritsSimplifiedScriptBeforeGenericChinese() {
        val profile = RemoteProfiles.parse("""[{"id":"script","label":"Source","translations":{
            "zh":{"label":"通用名","model":"通用型号","platformName":"通用平台"},
            "zh-Hans":{"label":"简体名","model":"简体型号"},"zh-CN":{"label":"大陆名"}
        }}]""").single()
        val display = profile.displayText(simplifiedChinese)
        assertEquals("大陆名", display.label)
        assertEquals("简体型号", display.model)
        assertEquals("通用平台", display.platformName)
    }

    @Test fun refreshedTranslationsDoNotInvalidateTheCoordinator() {
        val original = HeadUnitProfiles.BMW_ID85
        val translated = original.copy(translations = mapOf("en" to HeadUnitTranslation(label = "Updated label")))
        assertTrue(original.matchesCoordinatorProfile(translated))
        assertTrue(translated.matchesCoordinatorProfile(original))
        assertFalse(original.matchesCoordinatorProfile(translated.copy(requireFreshCtrlInvite = !original.requireFreshCtrlInvite)))
        assertFalse(original.matchesCoordinatorProfile(null))
    }

    @Test fun catalogCopyCanChangeWithoutInvalidatingTheListener() {
        val original = HeadUnitProfiles.BMW_ID85
        val edited = original.copy(label = "BMW iDrive", model = "MGU", notes = "Updated notes",
            verified = !original.verified, pairingHint = "Updated hint",
            listing = original.listing.copy(brandId = "other", brandName = "BMW", aliases = listOf("New alias")))
        assertTrue(original.matchesCoordinatorProfile(edited))
        assertTrue(edited.matchesCoordinatorProfile(original))
        assertFalse(original.matchesCoordinatorProfile(edited.copy(id = "another-model")))
        assertFalse(original.matchesCoordinatorProfile(edited.copy(allowOutboundIap2 = !original.allowOutboundIap2)))
    }
}
