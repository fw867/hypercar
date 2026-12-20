package io.github.hypercar.perm

import android.Manifest
import org.junit.Assert.assertEquals
import org.junit.Test

class AppPermissionsTest {
    @Test fun hotspotVisibilityDoesNotGateStartupOrReconnectOnAndroid13AndLater() {
        for (sdk in 31..32) assertEquals(
            listOf(PermGroup.Nearby, PermGroup.Location), AppPermissions.requiredGroups(sdk)
        )
        for (sdk in 33..37) assertEquals(
            listOf(PermGroup.Nearby, PermGroup.Notification), AppPermissions.requiredGroups(sdk)
        )
        assertEquals(
            setOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION),
            AppPermissions.perms(PermGroup.Location).toSet()
        )
    }
}
