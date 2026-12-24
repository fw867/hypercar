package io.github.hypercar.session

import io.github.hypercar.headunit.HeadUnitProfile
import io.github.hypercar.headunit.HeadUnitProfiles
import io.github.hypercar.net.CarNetworkReuse
import io.github.hypercar.settings.CarWithDisplay
import io.github.hypercar.settings.PairedReceiver
import io.github.hypercar.settings.SettingsStore

/** One per engine listener. Called on the main thread just before showing the hint. */
internal class CallMuteHint {
    private var shown = false

    fun take(enabled: Boolean, compat: Boolean, current: () -> Boolean): Boolean {
        if (shown || !enabled || compat || !current()) return false
        shown = true
        return true
    }
}

/** Entry lifecycle uses the attempt snapshot; wire protocol is negotiated separately in Rust. */
internal object CarLifeSourcePolicy {
    fun isGateway(source: String) = source == "carwith" || source == "system_carlife"
    fun nativeTrackKey(source: String, usage: Int) =
        (usage == 0xB5 || usage == 0xB6) && isGateway(source)
    fun receiverTheme(source: String, provider: CarWithSourceProvider?) =
        source == "system_carlife" || source == "carwith" && provider == CarWithSourceProvider.Xiaomi
    fun allowsInstrumentMap(source: String, provider: CarWithSourceProvider?) =
        source == "carwith" && (provider == CarWithSourceProvider.Xiaomi || provider == CarWithSourceProvider.Oppo)

    // Pin the provider at connection start. This alone never permits capture or a type-111 offer.
    fun instrumentMapCandidate(source: String, provider: CarWithSourceProvider?, systemPackage: String?,
                               enabled: Boolean): String? = when {
        !enabled -> null
        allowsInstrumentMap(source, provider) -> provider?.packageName
        source == "system_carlife" -> systemPackage?.takeIf { it in StartupRequirements.SYSTEM_MAP_PACKAGES }
        else -> null
    }

    // Motorcycle shares BMW's protocol ID but not its HUD behaviour.
    fun roundedHudTrip(source: String, profile: HeadUnitProfile) =
        source == "system_carlife" && profile.id == HeadUnitProfiles.BMW_ID85.id

    fun allowsLinkTrip(source: String) = isGateway(source)
    fun canPrepareBmwInbound(source: String, profile: HeadUnitProfile, peer: String?): Boolean =
        if (isGateway(source)) profile.id == HeadUnitProfiles.BMW_ID85.id && mac(peer) != null
        else profile.protocolProfileId.startsWith("bmw_")

    fun allowsCallAudio(source: String, systemCallAudio: Boolean, shizukuReady: Boolean,
                        provider: CarWithSourceProvider? = null, carPlusCalls: Boolean = true,
                        xiaomiCalls: Boolean = true) =
        source == "carwith" && when (provider) {
            CarWithSourceProvider.Xiaomi -> xiaomiCalls
            CarWithSourceProvider.Oppo -> carPlusCalls
            null -> true
        } ||
            source == "system_carlife" && systemCallAudio && shizukuReady

    fun carPlusCallKey(profileId: String) = "carplus_call_audio_$profileId"
    fun xiaomiCallKey(profileId: String) = "xiaomi_call_audio_$profileId"

    fun callMuteKey(profileId: String, source: String, provider: CarWithSourceProvider?): String {
        val route = if (source == "carwith") provider?.name ?: "unknown" else source
        return "call_mute_compat_${route}_$profileId"
    }

    fun allowsSelfCallAudio(source: String, enabled: Boolean, shizukuReady: Boolean) =
        enabled && shizukuReady && source == "car_ui"

    fun shouldReopen(source: String, startup: Boolean) =
        source == "carwith" || source == "system_carlife" && startup

    fun recoverMissingFirstFrame(source: String, profile: HeadUnitProfile, provider: CarWithSourceProvider?) =
        source == "carwith" && profile.id == HeadUnitProfiles.GENERIC.id && provider == CarWithSourceProvider.Xiaomi

    fun recoverHonorFirstFrame(source: String, profile: HeadUnitProfile, manufacturer: String, engine: String?) =
        source == "system_carlife" && profile.id == HeadUnitProfiles.BMW_ID9.id &&
            manufacturer.equals("HONOR", true) && engine == HonorCarLifeShortcut.ENGINE

    fun prewarmSize(systemCarLife: Boolean, cached: CarWithDisplay?, manualSize: Pair<Int, Int>): Pair<Int, Int> =
        cached?.let { it.width to it.height } ?: if (systemCarLife) manualSize else
            SettingsStore.DEFAULT_VIDEO_WIDTH to SettingsStore.DEFAULT_VIDEO_HEIGHT

    fun systemCanvasKey(profile: String, activePeer: String?, hotspotPeer: String?,
                        selectedPeer: String?, aclWakePeer: String?): String? {
        val hotspot = hotspotPeer?.takeIf { it.equals(activePeer, true) && (selectedPeer.isNullOrBlank() || it.equals(selectedPeer, true)) }
        val wake = aclWakePeer?.takeIf {
            it.equals(selectedPeer, true) && (activePeer.isNullOrBlank() || it.equals(activePeer, true))
        }
        return PairingEvidence.canvasKey(profile, hotspot, wake)
    }

    data class HuIdentity(val address: String, val name: String)
    private fun mac(value: String?) = CarNetworkReuse.mac(value)?.uppercase(java.util.Locale.ROOT)
        ?.takeUnless { it == "FF:FF:FF:FF:FF:FF" }

    fun huIdentity(receiver: String?, target: String?, targetName: String?, paired: Set<String>): HuIdentity? {
        val selected=mac(target)
        val address=mac(receiver) ?: selected ?: return null
        val remembered=paired.firstOrNull { mac(it.substringBefore('|')) == address }
            ?.let(PairedReceiver::fromRecord)?.protocolName?.takeIf { it.isNotBlank() }
        val name=targetName?.takeIf { selected == address && it.isNotBlank() } ?: remembered ?: address
        return HuIdentity(address,name.trim().take(128))
    }
}
