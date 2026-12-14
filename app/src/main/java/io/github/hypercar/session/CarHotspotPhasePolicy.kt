package io.github.hypercar.session

import io.github.hypercar.headunit.HeadUnitProfiles

/** T113 needs Bluetooth activation even if Android still has the last hotspot. */
internal object CarHotspotPhasePolicy {
    fun cacheResumeBlockReason(profileId: String): String? = when (profileId) {
        HeadUnitProfiles.LANTONDA_T113_ID -> "t113_waiting_for_live_credentials"
        HeadUnitProfiles.LINCOLN_ID -> "lincoln_waiting_for_live_credentials"
        else -> null
    }

    fun releaseLease(profileId: String, stopOrigin: String): Boolean =
        profileId == HeadUnitProfiles.LINCOLN_ID || profileId == HeadUnitProfiles.LANTONDA_T113_ID &&
            (stopOrigin == "app_stop" || stopOrigin == "app_retry")
}
