package io.github.hypercar.headunit

import org.junit.Assert.*
import org.junit.Test

class LincolnZephyrInboundProfileTest {
    private val profile = HeadUnitProfiles.LINCOLN_ZEPHYR_INBOUND

    @Test fun knocksOnceOnBluetoothLinkWithoutChangingAnythingElseFromGeneric() {
        assertFalse(profile.allowOutboundIap2)
        // 车机只在开机时自己连入，其余时候靠手机敲一次门；蓝牙连上时只断媒体音频，通话链路留给系统原生处理。
        assertTrue(profile.dialOnCarBluetoothLink)
        assertTrue(profile.keepCallAudioProfile)
        // 握手、引擎配置与缓存键都继续按通用档案走，少掉的只有持续出站拨号。
        assertEquals(HeadUnitProfiles.GENERIC.id, profile.protocolProfileId)
        // 换成通用档案的标识后必须与「通用档案关掉出站拨号、打开连上敲门、保留通话链路」完全相同：连接策略一项不差。
        val generic = HeadUnitProfiles.GENERIC
        val sameIdentity = profile.copy(id = generic.id, label = generic.label, model = generic.model,
            notes = generic.notes, verified = generic.verified, listing = generic.listing,
            pairingHint = generic.pairingHint, minVersionCode = generic.minVersionCode)
        assertEquals(
            generic.copy(allowOutboundIap2 = false, dialOnCarBluetoothLink = true, keepCallAudioProfile = true),
            sameIdentity,
        )
    }

    @Test fun remoteOverrideCannotDropHfpOrStartContinuousDialingForCorsair() {
        val parsed = RemoteProfiles.parse("""[{"id":"lincoln_zephyr_inbound","allowOutboundIap2":true,
            "dropProfilesBeforeIap2":true,"keepCallAudioProfile":false,"nbtAudioFirst":true}]""").single()
        assertFalse(parsed.nbtAudioFirst)
        assertTrue(parsed.keepCallAudioProfile)
        assertTrue(parsed.usesLinkedDial)
        assertFalse(parsed.allowOutboundIap2)
        assertFalse(HeadUnitProfiles.LINCOLN.keepCallAudioProfile)
        assertFalse(HeadUnitProfiles.BMW_ID85.usesLinkedDial)
    }

    @Test fun knockingOnLinkIsOffEverywhereElse() {
        assertFalse(HeadUnitProfiles.GENERIC.dialOnCarBluetoothLink)
        assertTrue(HeadUnitProfiles.builtin.filter { it.dialOnCarBluetoothLink }
            .all { !it.allowOutboundIap2 })
    }

    @Test fun isTheOnlyPassiveProfileThatStillSpeaksTheGenericProtocol() {
        val passiveGeneric = HeadUnitProfiles.builtin
            .filter { it.protocolProfileId == HeadUnitProfiles.GENERIC.id && !it.allowOutboundIap2 }
        assertEquals(listOf(profile.id), passiveGeneric.map { it.id })
        assertTrue(HeadUnitProfiles.GENERIC.allowOutboundIap2)
    }

    @Test fun isSelectableUnderLincolnAndMarkedUnverified() {
        assertTrue(HeadUnitProfiles.builtin.any { it.id == profile.id })
        assertEquals(HeadUnitProfiles.LINCOLN.listing.brandId, profile.listing.brandId)
        assertFalse(profile.verified)
    }
}
