package io.github.hypercar.net

import io.github.hypercar.net.InternetRoute.Candidate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class InternetRouteTest {
    private val wifi = Candidate("wifi", validated = true, cellular = false)
    private val mobile = Candidate("mobile", validated = true, cellular = true)
    private val car = Candidate("car", validated = false, cellular = false)

    @Test fun validatedDefaultWinsRegardlessOfEnumerationOrder() {
        assertEquals("wifi", InternetRoute.choose("wifi", listOf(mobile, wifi)))
        assertEquals("mobile", InternetRoute.choose("mobile", listOf(wifi, mobile)))
    }

    @Test fun carHotspotDoesNotDisplaceAnInternetRoute() {
        assertEquals("mobile", InternetRoute.choose("car", listOf(car, mobile)))
        assertEquals("wifi", InternetRoute.choose("car", listOf(car, mobile.copy(validated = false), wifi)))
        assertEquals("mobile", InternetRoute.choose("car", listOf(car, mobile.copy(validated = false))))
        assertNull(InternetRoute.choose("car", listOf(car)))
    }

    @Test fun missingOrRetiredDefaultFallsBackToAvailableNetworks() {
        assertEquals("wifi", InternetRoute.choose(null, listOf(wifi)))
        assertEquals("mobile", InternetRoute.choose("wifi", listOf(mobile)))
        assertNull(InternetRoute.choose("wifi", emptyList()))
    }
}
