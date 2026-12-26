package io.github.hypercar.carui

import org.junit.Assert.*
import org.junit.Test
import java.time.Instant
import java.time.LocalDate

class ThemeWeatherTest {
    private val dates = (0L..6L).joinToString { "\"${LocalDate.of(2026,12,28).plusDays(it)}\"" }
    private val response = """{"timezone":"Asia/Shanghai","current":{"time":"2026-12-28T23:45","temperature_2m":3.5,"weather_code":2},
        "daily":{"time":[$dates],"temperature_2m_min":[-4,-3,-2,0,1,2,3],"temperature_2m_max":[7,8,9,10,11,12,13],
        "weather_code":[1,2,3,45,61,73,95],"precipitation_probability_max":[0,null,5,30,90,51,100]}}"""

    @Test fun localMidnightDropsYesterdayAndOldDataExpiresEvenOffline() {
        val data = CityForecast.parse("test", response)
        val now = Instant.parse("2026-12-28T15:50:00Z")
        assertEquals(4, data.current(now))
        for (count in listOf(1, 3, 7)) assertEquals(count, data.days(count, now).size)
        assertEquals(-4, data.days(1, now).single().low)
        assertNull(data.days(3, now)[1].rainPercent)
        val after = now.plusSeconds(600)
        assertEquals(6, data.days(7, after).size)
        assertEquals(-3, data.days(1, after).single().low)
        assertNull(data.current(now.plusSeconds(5400)))
        assertTrue(data.days(7, now.plusSeconds(21600)).isEmpty())
        assertTrue(data.days(1, now.minusSeconds(7200)).isEmpty())
    }

    @Test fun badOrIncompleteForecastIsNotPublished() {
        for (s in listOf(response.take(100), response.replace("2026-12-30", "2026-12-29"),
            response.replace("7,8,9", "-8,8,9"), response.replace("73,95", "73"))) {
            assertTrue(runCatching { CityForecast.parse("test", s) }.isFailure)
        }
    }

    @Test fun forecastRequestUsesOnlyRoundedCoordinates() {
        assertEquals("latitude=31.2&longitude=121.5", WeatherCity("a", "b", 31.22222, 121.45806).grid())
        assertEquals("latitude=-33.9&longitude=18.4", WeatherCity("", "", -33.91, 18.421).grid())
        assertTrue(runCatching { WeatherCity("", "", Double.NaN, 0.0) }.isFailure)
    }
}
