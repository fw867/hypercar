package io.github.hypercar.carui

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.Geocoder
import android.location.Location
import android.location.LocationManager
import android.os.CancellationSignal
import android.os.SystemClock
import io.github.hypercar.net.InternetRoute
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.net.URLEncoder
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.Locale
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.math.roundToInt

internal data class ForecastDay(val date: LocalDate, val low: Int, val high: Int, val code: Int, val rainPercent: Int?)
internal data class CityForecast(
    val city: String, val zone: ZoneId, val updated: Instant, val temperature: Int, val code: Int,
    val daily: List<ForecastDay>,
) {
    fun days(count: Int, now: Instant): List<ForecastDay> {
        require(count == 1 || count == 3 || count == 7)
        if (now.epochSecond - updated.epochSecond !in -900L..21600L) return emptyList()
        val today = now.atZone(zone).toLocalDate()
        return daily.dropWhile { it.date < today }.take(count).takeIf { it.firstOrNull()?.date == today }.orEmpty()
    }

    fun current(now: Instant) = temperature.takeIf { now.epochSecond - updated.epochSecond in -900L..5400L }

    companion object {
        fun parse(city: String, raw: String): CityForecast {
            val json = JSONObject(raw)
            val zone = ZoneId.of(json.getString("timezone"))
            val current = json.getJSONObject("current")
            val updated = LocalDateTime.parse(current.getString("time")).atZone(zone)
            val d = json.getJSONObject("daily")
            val days = List(7) { i ->
                val date = LocalDate.parse(d.getJSONArray("time").getString(i))
                require(date == updated.toLocalDate().plusDays(i.toLong()))
                val lo = d.getJSONArray("temperature_2m_min").getDouble(i).roundToInt()
                val hi = d.getJSONArray("temperature_2m_max").getDouble(i).roundToInt()
                require(lo in -100..75 && hi in lo..75)
                val code = d.getJSONArray("weather_code").getInt(i).also { require(it in 0..99) }
                val rain = d.optJSONArray("precipitation_probability_max")?.optInt(i, -1)?.takeIf { it in 0..100 }
                ForecastDay(date, lo, hi, code, rain)
            }
            return CityForecast(city, zone, updated.toInstant(),
                current.getDouble("temperature_2m").roundToInt().also { require(it in -100..75) },
                current.getInt("weather_code").also { require(it in 0..99) }, days)
        }
    }
}

internal data class WeatherCity(val name: String, val label: String, val latitude: Double, val longitude: Double) {
    init {
        require(latitude in -90.0..90.0 && longitude in -180.0..180.0)
        require(name.length <= 96 && label.length <= 256)
    }
    fun grid() = "latitude=${(latitude * 10).roundToInt() / 10.0}&longitude=${(longitude * 10).roundToInt() / 10.0}"
}

internal sealed class WeatherChoice {
    object Off : WeatherChoice()
    object Follow : WeatherChoice()
    data class Manual(val city: WeatherCity) : WeatherChoice()
}

internal class WeatherCooldown {
    private var retryAt = 0L
    private var misses = 0

    fun remaining(now: Long) = (retryAt - now).coerceAtLeast(0L)

    fun finish(now: Long, missingFix: Boolean) {
        misses = if (missingFix) misses + 1 else 0
        retryAt = now + if (misses in 1..2) 45_000L else 600_000L
    }
}

// On Android 12 the synchronous binder call may ignore interruption. Never join
// a stuck lookup from the weather mutex, or queue more coordinates behind it.
internal class LegacyCityLookup {
    private val worker = ThreadPoolExecutor(0, 1, 30, TimeUnit.SECONDS, SynchronousQueue()) {
        task -> Thread(task, "weather-city").apply { isDaemon = true }
    }

    suspend fun <T> lookup(timeoutMs: Long, read: () -> T?): T? = withTimeoutOrNull(timeoutMs) {
        suspendCancellableCoroutine { callback ->
            try {
                val job = worker.submit {
                    val result = try { read() } catch (_: Exception) { null }
                    if (callback.isActive) callback.resume(result)
                }
                callback.invokeOnCancellation { job.cancel(true) }
            } catch (_: RejectedExecutionException) {
                callback.resume(null)
            }
        }
    }
}

internal suspend fun <T> weatherFix(
    fine: Boolean, enabled: (String) -> Boolean, request: suspend (String) -> T?,
): T? {
    val providers = if (fine) listOf(LocationManager.NETWORK_PROVIDER, LocationManager.GPS_PROVIDER)
        else listOf(LocationManager.NETWORK_PROVIDER)
    for (provider in providers) {
        currentCoroutineContext().ensureActive()
        try {
            if (enabled(provider)) withTimeoutOrNull(7_000) { request(provider) }?.let { return it }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            // Provider removed or access revoked between isProviderEnabled and the request.
        }
    }
    return null
}

internal object ThemeWeather {
    private const val PREF = "theme_weather"
    private val lock = Mutex()
    private val _choice = MutableStateFlow<WeatherChoice>(WeatherChoice.Off)
    val choice = _choice.asStateFlow()
    private val _forecast = MutableStateFlow<CityForecast?>(null)
    val forecast = _forecast.asStateFlow()
    private var revision = 0L
    private val legacyCity by lazy { LegacyCityLookup() }
    private var cooldown = WeatherCooldown()
    private var lastGrid: String? = null
    private var lastFetch = 0L

    private fun prefs(context: Context) = context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
    fun init(context: Context) {
        val prefs = prefs(context)
        _choice.value = runCatching {
            when (val mode = prefs.getString("source", null)) {
                null -> WeatherChoice.Off
                "auto" -> WeatherChoice.Follow
                else -> JSONObject(mode).run { WeatherChoice.Manual(WeatherCity(
                    getString("name"), getString("label"), getDouble("lat"), getDouble("lon"))) }
            }
        }.getOrDefault(WeatherChoice.Off)
        if (_choice.value != WeatherChoice.Off) runCatching {
            val city = prefs.getString("city", null) ?: return
            val data = CityForecast.parse(city, prefs.getString("data", null) ?: return)
            if (data.days(1, Instant.now()).isNotEmpty()) _forecast.value = data
        }
    }

    @Synchronized fun choose(context: Context, next: WeatherChoice) {
        if (_choice.value == next) return
        val source = when (next) {
            is WeatherChoice.Manual -> with(next.city) { JSONObject().put("name", name).put("label", label)
                .put("lat", latitude).put("lon", longitude).toString() }
            WeatherChoice.Follow -> "auto"
            WeatherChoice.Off -> null
        }
        revision++
        cooldown = WeatherCooldown()
        lastGrid = null
        prefs(context).edit().clear().putString("source", source).apply()
        _forecast.value = null
        _choice.value = next
    }

    private fun fetch(context: Context, url: String): String {
        val connection = InternetRoute.open(context, url, 5000, 6000)
        return try {
            connection.instanceFollowRedirects = false
            require(connection.responseCode == 200)
            connection.inputStream.use { it.readThemeBytes(64 * 1024) }.decodeToString(throwOnInvalidSequence = true)
        } finally { connection.disconnect() }
    }

    suspend fun search(context: Context, query: String): List<WeatherCity> = withContext(Dispatchers.IO) {
        val name = URLEncoder.encode(query.trim().take(64), "UTF-8")
        val language = if (Locale.getDefault().language == "zh") "zh" else "en"
        val obj = JSONObject(fetch(context, "https://geocoding-api.open-meteo.com/v1/search?name=$name&count=6&language=$language"))
        val items = obj.optJSONArray("results") ?: return@withContext emptyList()
        List(minOf(items.length(), 6)) { i ->
            val r = items.getJSONObject(i)
            val title = r.getString("name")
            val label = listOf(title, r.optString("admin1"), r.optString("country")).filter { it.isNotBlank() }
                .distinct().joinToString(" · ")
            WeatherCity(title, label, r.getDouble("latitude"), r.getDouble("longitude"))
        }
    }

    fun allowed(context: Context) =
        context.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
        context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    @Suppress("DEPRECATION")
    private suspend fun cityName(context: Context, lat: Double, lon: Double): String {
        val geocoder = Geocoder(context, Locale.getDefault())
        val item = if (android.os.Build.VERSION.SDK_INT >= 33) withTimeoutOrNull(4500) {
            suspendCancellableCoroutine<android.location.Address?> { callback ->
                geocoder.getFromLocation(lat, lon, 1, object : Geocoder.GeocodeListener {
                    override fun onGeocode(addresses: MutableList<android.location.Address>) {
                        if (callback.isActive) callback.resume(addresses.firstOrNull())
                    }
                    override fun onError(errorMessage: String?) {
                        if (callback.isActive) callback.resume(null)
                    }
                })
            }
        } else legacyCity.lookup(4500) { geocoder.getFromLocation(lat, lon, 1)?.firstOrNull() }
        return item?.let { it.locality ?: it.subAdminArea ?: it.subLocality ?: it.adminArea }.orEmpty()
    }

    @Suppress("MissingPermission", "DEPRECATION")
    private suspend fun locate(context: Context): WeatherCity? {
        if (!allowed(context)) return null
        val lm = context.getSystemService(LocationManager::class.java) ?: return null
        if (!lm.isLocationEnabled) return null
        fun fresh(it: Location) = (SystemClock.elapsedRealtimeNanos() - it.elapsedRealtimeNanos) in 0L..900_000_000_000L &&
            (!it.hasAccuracy() || it.accuracy <= 25_000)
        val fine = context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val location = listOf(LocationManager.PASSIVE_PROVIDER, LocationManager.NETWORK_PROVIDER, LocationManager.GPS_PROVIDER)
            .mapNotNull { runCatching { lm.getLastKnownLocation(it) }.getOrNull() }.filter(::fresh)
            .maxByOrNull { it.elapsedRealtimeNanos }
            ?: weatherFix(fine, lm::isProviderEnabled) { provider ->
                suspendCancellableCoroutine<Location?> { callback ->
                    val cancel = CancellationSignal()
                    callback.invokeOnCancellation { cancel.cancel() }
                    lm.getCurrentLocation(provider, cancel, context.mainExecutor) {
                        if (callback.isActive) callback.resume(it)
                    }
                }?.takeIf(::fresh)
            } ?: return null
        // The reverse lookup is by the OS. Never expose a precise fix to a theme or forecast server.
        val lat = (location.latitude * 100).roundToInt() / 100.0
        val lon = (location.longitude * 100).roundToInt() / 100.0
        val name = try { cityName(context, lat, lon) } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) { "" }
        return WeatherCity(name, name, lat, lon)
    }

    @Synchronized fun nextRefreshDelay() = cooldown.remaining(SystemClock.elapsedRealtime()).coerceAtLeast(1000L)

    // Reopening settings can bypass a failed lookup without discarding a fresh same-city forecast.
    suspend fun refresh(context: Context, retry: Boolean = false) = withContext(Dispatchers.IO) {
        lock.withLock {
            val (source, token) = synchronized(this@ThemeWeather) {
                val retryMissing = retry && _forecast.value?.current(Instant.now()) == null
                if (_choice.value == WeatherChoice.Off ||
                    (!retryMissing && cooldown.remaining(SystemClock.elapsedRealtime()) > 0)) return@withLock
                _choice.value to revision
            }
            var missingFix = false
            try {
                val city = when (source) {
                    is WeatherChoice.Manual -> source.city
                    WeatherChoice.Follow -> locate(context) ?: run {
                        missingFix = true
                        io.github.hypercar.session.HyperCarRepo.log("THEME-WEATHER: no recent fix, permission=${allowed(context)}")
                        return@withLock
                    }
                    WeatherChoice.Off -> return@withLock
                }
                val grid = city.grid()
                ensureActive()
                synchronized(this@ThemeWeather) {
                    if (revision != token || source == WeatherChoice.Follow && !allowed(context)) return@withLock
                    if (lastGrid == grid && _forecast.value?.city == city.name &&
                        SystemClock.elapsedRealtime() - lastFetch < 3600_000L &&
                        _forecast.value?.days(7, Instant.now())?.size == 7) return@withLock
                    if (_forecast.value?.city != city.name || lastGrid != null && lastGrid != grid) {
                        _forecast.value = null
                        prefs(context).edit().remove("city").remove("data").apply()
                    }
                }
                val response = fetch(context, "https://api.open-meteo.com/v1/forecast?$grid" +
                    "&current=temperature_2m,weather_code&daily=weather_code,temperature_2m_max,temperature_2m_min," +
                    "precipitation_probability_max&timezone=auto&forecast_days=7")
                val raw = JSONObject(response).run {
                    JSONObject().put("timezone", getString("timezone")).put("current", getJSONObject("current"))
                        .put("daily", getJSONObject("daily")).toString()
                }
                val data = CityForecast.parse(city.name, raw)
                require(data.days(1, Instant.now()).isNotEmpty())
                ensureActive()
                synchronized(this@ThemeWeather) {
                    if (revision != token || source == WeatherChoice.Follow && !allowed(context)) return@withLock
                    lastGrid = grid
                    lastFetch = SystemClock.elapsedRealtime()
                    prefs(context).edit().putString("city", city.name).putString("data", raw).apply()
                    _forecast.value = data
                }
                io.github.hypercar.session.HyperCarRepo.log("THEME-WEATHER: auto=${source == WeatherChoice.Follow} named=${city.name.isNotBlank()} days=${data.daily.size}")
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                io.github.hypercar.session.HyperCarRepo.log("THEME-WEATHER: unavailable ${error.javaClass.simpleName}")
                // A failed lookup must not cancel projection. Only the last same-city data can still be used.
            } finally {
                synchronized(this@ThemeWeather) {
                    if (revision == token && isActive) cooldown.finish(SystemClock.elapsedRealtime(), missingFix)
                }
            }
        }
    }
}
