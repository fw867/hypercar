package io.github.hypercar.headunit

import android.content.Context
import android.content.res.Configuration
import androidx.core.os.LocaleListCompat
import io.github.hypercar.R
import java.util.Locale

/** Optional display fields supplied by a remote profile for one BCP 47 language tag. */
data class HeadUnitTranslation(
    val label: String? = null,
    val model: String? = null,
    val notes: String? = null,
    val pairingHint: String? = null,
    val brandName: String? = null,
    val platformName: String? = null,
    val vehicleModels: List<String>? = null,
)

internal data class HeadUnitDisplayText(
    val label: String,
    val model: String,
    val notes: String,
    val pairingHint: String?,
    val brandName: String,
    val platformName: String,
    val vehicleModels: List<String>,
)

/** Keep Android resource access out of the catalog and protocol models. */
internal class ProfileLanguage(val locale: Locale, private val resolve: (Int) -> String, resourceLocale: Locale = locale) {
    val fallbackTags = buildSet {
        var tag = locale.stripExtensions().toLanguageTag()
        while ('-' in tag) {
            add(tag)
            tag = tag.substringBeforeLast('-')
        }
        // Android can select the zh-Hans resources for a system locale such as zh-CN.
        if (resourceLocale.script.isNotEmpty()) {
            val scriptTag = "${locale.language}-${resourceLocale.script}"
            if (locale.country.isNotEmpty()) add("$scriptTag-${locale.country}")
            add(scriptTag)
        }
        add(locale.language)
    }

    fun text(source: String): String = catalogStrings[source]?.let(resolve) ?: source
}

internal fun Context.profileLanguage(): ProfileLanguage {
    val effective = Locale.forLanguageTag(getString(R.string.profile_content_language))
    val locales = resources.configuration.locales
    val locale = (0 until locales.size()).map { locales[it] }
        .firstOrNull { LocaleListCompat.matchesLanguageAndScript(effective, it) } ?: effective
    return ProfileLanguage(locale, ::getString, effective)
}

internal fun Context.englishProfileLanguage(): ProfileLanguage = createConfigurationContext(
    Configuration(resources.configuration).apply { setLocale(Locale.ENGLISH) },
).profileLanguage()

internal fun HeadUnitProfile.displayText(context: Context): HeadUnitDisplayText = displayText(context.profileLanguage())

internal fun HeadUnitProfile.displayText(language: ProfileLanguage): HeadUnitDisplayText {
    val localized = language.fallbackTags.mapNotNull(translations::get)
    return HeadUnitDisplayText(
        localized.firstNotNullOfOrNull { it.label } ?: language.text(label),
        localized.firstNotNullOfOrNull { it.model } ?: language.text(model),
        localized.firstNotNullOfOrNull { it.notes } ?: language.text(notes),
        (localized.firstNotNullOfOrNull { it.pairingHint } ?: pairingHint?.let(language::text))?.ifBlank { null },
        localized.firstNotNullOfOrNull { it.brandName } ?: language.text(listing.brandName),
        localized.firstNotNullOfOrNull { it.platformName } ?: language.text(listing.platformName),
        localized.firstNotNullOfOrNull { it.vehicleModels } ?: listing.vehicleModels.map(language::text),
    )
}

// Old downloads contain only source text. Match the displayed value, so new or customized
// wording in a remote profile is never replaced with a stale translation based on its ID.
private val catalogStrings: Map<String, Int> by lazy {
    with(HeadUnitProfiles) {
        mapOf(
            "电动车" to R.string.profile_electric_vehicles,
            "雅迪仪表" to R.string.profile_yadea_cluster,
            "Wi-Fi 仪表投屏" to R.string.profile_wifi_cluster,
            "摩托车" to R.string.profile_motorcycles,
            "通用" to R.string.profile_general,
            "浏览器投屏" to R.string.browser_title,
            "桌面接收端" to R.string.profile_desktop_receivers,
            "未分类" to R.string.profile_uncategorized,
            BMW_ID85.listing.brandName to R.string.profile_bmw_id85_brand_name,
            BMW_ID85.notes to R.string.profile_bmw_id85_notes,
            BMW_ID85.pairingHint!! to R.string.profile_bmw_id85_pairing_hint,
            BMW_ID6.notes to R.string.profile_bmw_id6_notes,
            BMW_ID6.pairingHint!! to R.string.profile_bmw_id6_pairing_hint,
            BMW_ID9.model to R.string.profile_bmw_id9_model,
            BMW_ID9.notes to R.string.profile_bmw_id9_notes,
            BMW_ID9.pairingHint!! to R.string.profile_bmw_id9_pairing_hint,
            WIRELESS_BOX.label to R.string.profile_wireless_box_label,
            WIRELESS_BOX.model to R.string.profile_wireless_box_model,
            WIRELESS_BOX.notes to R.string.profile_wireless_box_notes,
            "适用于连接后黑屏或触摸无响应的无线转接盒。使用 H.264 和实时音频，按盒子上报的屏幕尺寸适配。" to R.string.profile_wireless_box_notes,
            WIRELESS_BOX.pairingHint!! to R.string.profile_wireless_box_pairing_hint,
            ZHIDUOJING_AIBOX.label to R.string.profile_zhiduojing_aibox_label,
            ZHIDUOJING_AIBOX.model to R.string.profile_zhiduojing_aibox_model,
            ZHIDUOJING_AIBOX.notes to R.string.profile_zhiduojing_aibox_notes,
            GENERIC.label to R.string.profile_generic_label,
            "通用配置" to R.string.profile_remote_generic_label,
            GENERIC.model to R.string.profile_generic_model,
            GENERIC.notes to R.string.profile_generic_notes,
            GENERIC.pairingHint!! to R.string.profile_generic_pairing_hint,
            MOTORCYCLE.label to R.string.profile_motorcycle_label,
            MOTORCYCLE.model to R.string.profile_motorcycle_model,
            MOTORCYCLE.listing.brandName to R.string.profile_motorcycle_brand_name,
            MOTORCYCLE.notes to R.string.profile_motorcycle_notes,
            MOTORCYCLE.pairingHint!! to R.string.profile_motorcycle_pairing_hint,
            WINPLAY.model to R.string.profile_winplay_model,
            WINPLAY.notes to R.string.profile_winplay_notes,
            WINPLAY.pairingHint!! to R.string.profile_winplay_pairing_hint,
            AUDI_MIB3.listing.brandName to R.string.profile_audi_mib3_brand_name,
            AUDI_MHI2Q.notes to R.string.profile_audi_mhi2q_notes,
            AUDI_MIB3.notes to R.string.profile_audi_mib3_notes,
            AUDI_HCP3.notes to R.string.profile_audi_hcp3_notes,
            AUDI_MIB3.pairingHint!! to R.string.profile_audi_mib3_pairing_hint,
            VOLKSWAGEN.label to R.string.profile_volkswagen_label,
            VOLKSWAGEN.model to R.string.profile_volkswagen_model,
            "帕萨特 2025" to R.string.profile_passat_2025,
            VOLKSWAGEN.notes to R.string.profile_volkswagen_notes,
            VOLKSWAGEN.pairingHint!! to R.string.profile_volkswagen_pairing_hint,
            CITROEN.label to R.string.profile_citroen_label,
            CITROEN.listing.brandName to R.string.profile_citroen_brand_name,
            CITROEN.model to R.string.profile_citroen_model,
            "凡尔赛 C5 X" to R.string.profile_citroen_c5x,
            CITROEN.notes to R.string.profile_citroen_notes,
            CITROEN.pairingHint!! to R.string.profile_citroen_pairing_hint,
            CITROEN_VISTEON.label to R.string.profile_citroen_visteon_label,
            CITROEN_VISTEON.notes to R.string.profile_citroen_visteon_notes,
            CITROEN_VISTEON.pairingHint!! to R.string.profile_citroen_visteon_pairing_hint,
            MERCEDES_MBUX.label to R.string.profile_mercedes_mbux_label,
            MERCEDES_MBUX.model to R.string.profile_mercedes_mbux_model,
            MERCEDES_MBUX.notes to R.string.profile_mercedes_mbux_notes,
            MERCEDES_MBUX.pairingHint!! to R.string.profile_mercedes_mbux_pairing_hint,
            TOYOTA_WILDLANDER.label to R.string.profile_toyota_wildlander_label,
            TOYOTA_WILDLANDER.model to R.string.profile_toyota_wildlander_model,
            TOYOTA_WILDLANDER.listing.platformName to R.string.profile_toyota_wildlander_platform_name,
            "威兰达" to R.string.profile_wildlander,
            TOYOTA_WILDLANDER.notes to R.string.profile_toyota_wildlander_notes,
            TOYOTA_WILDLANDER_PAIRING_HINT to R.string.profile_toyota_wildlander_hint,
            LINCOLN.label to R.string.profile_lincoln_label,
            LINCOLN.listing.brandName to R.string.profile_lincoln_brand_name,
            LINCOLN.listing.platformName to R.string.profile_lincoln_platform_name,
            "航海家" to R.string.profile_lincoln_nautilus,
            LINCOLN.notes to R.string.profile_lincoln_notes,
            LINCOLN.pairingHint!! to R.string.profile_lincoln_hint,
            LINCOLN_ZEPHYR_INBOUND.label to R.string.profile_lincoln_corsair_label,
            LINCOLN_ZEPHYR_INBOUND.model to R.string.profile_lincoln_corsair_model,
            LINCOLN_ZEPHYR_INBOUND.listing.platformName to R.string.profile_lincoln_corsair_platform_name,
            LINCOLN_ZEPHYR_INBOUND.notes to R.string.profile_lincoln_corsair_notes,
            LINCOLN_ZEPHYR_INBOUND.pairingHint!! to R.string.profile_lincoln_corsair_hint,
            HONDA_HFT1.label to R.string.profile_honda_hft1_label,
            HONDA_HFT1.listing.brandName to R.string.profile_honda_brand_name,
            HONDA_HFT1.notes to R.string.profile_honda_hft1_notes,
            HYUNDAI_CCNC.label to R.string.profile_hyundai_ccnc_label,
            HYUNDAI_CCNC.listing.brandName to R.string.profile_hyundai_brand_name,
            HYUNDAI_CCNC.notes to R.string.profile_hyundai_ccnc_notes,
            HYUNDAI_CCNC.pairingHint!! to R.string.profile_hyundai_ccnc_hint,
            GM_CADILLAC.label to R.string.profile_gm_cadillac_label,
            GM_CADILLAC.listing.brandName to R.string.profile_cadillac_brand_name,
            GM_CADILLAC.notes to R.string.profile_gm_cadillac_notes,
            GM_CADILLAC.pairingHint!! to R.string.profile_gm_cadillac_hint,
            // The previous downloaded catalog still has the original T113 wording.
            "NFCK 后装" to R.string.profile_lantonda_t113_model,
            "T113 / NFCK" to R.string.profile_lantonda_platform_name,
            "通过蓝牙获取热点凭据后等待车机邀请。支持 ColorOS Car+ 画面源。" to R.string.profile_lantonda_t113_notes,
            CHERY_H3.label to R.string.profile_chery_label,
            CHERY_H3.listing.brandName to R.string.profile_chery_brand,
            CHERY_H3.notes to R.string.profile_chery_notes,
            CHERY_H3.pairingHint!! to R.string.profile_chery_hint,
            LANTONDA_T113.label to R.string.profile_lantonda_t113_label,
            LANTONDA_T113.model to R.string.profile_lantonda_t113_model,
            LANTONDA_T113.listing.brandName to R.string.profile_lantonda_brand_name,
            LANTONDA_T113.listing.platformName to R.string.profile_lantonda_platform_name,
            LANTONDA_T113.notes to R.string.profile_lantonda_t113_notes,
            LANTONDA_T113.pairingHint!! to R.string.profile_lantonda_t113_hint,
            // Published wording still eligible under the legacy catalog merge rules.
            "首次要在 iDrive 里把这个设备选成 CarPlay 手机（车机会弹确认）" to R.string.profile_legacy_idrive_hint,
            "首次要在车机里把本机选成 CarPlay 手机（部分车机会弹确认）" to R.string.profile_legacy_carplay_hint,
            "适用于 2023 款威兰达航盛车机。保留通用连接流程，暂停空媒体库更新以验证掉线问题。" to R.string.profile_legacy_wildlander_notes,
        )
    }
}
