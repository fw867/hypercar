package io.github.hypercar.carui

import android.content.Context
import android.content.res.Configuration
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.SystemClock
import android.view.Surface
import io.github.hypercar.iap2.WifiIap2Bridge
import io.github.hypercar.navigation.AmapLinkNavigation
import io.github.hypercar.navigation.AmapNavigation
import io.github.hypercar.navigation.desiredMapNight
import io.github.hypercar.session.HyperCarRepo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

internal class MapBackdropSource(val provider: MapProvider, val repairable: Boolean,
                                val input: Surface, val cardComposite: Surface?)

/** Per projection monitor. Only touches the two surfaces already feeding the map and its composite. */
internal class MapBackdropProbe(
    private val app: Context, private val scope: CoroutineScope, private val reader: LockedProjectionProbe,
    private val log: (String) -> Unit,
) {
    private val evidence = AmapBackdrop()
    private val motion = AmapVehicleMotion()
    private var job: Job? = null
    private val cadence = MapBackdropCadence()
    private var diagnosticAt = 0L
    private var reported: String? = null
    private var lastPage: CarTouchPage.Stamp? = null
    private var lastOutput: Any? = null
    private var lastStream: Long? = null

    fun close() { job?.cancel() }

    private fun progress(): AmapProgress? {
        val ui = CarReceiverUi.state.value
        val systemNight = app.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK ==
            Configuration.UI_MODE_NIGHT_YES
        if (!HyperCarRepo.mapNavigationAllowed) return null
        val night = desiredMapNight(ui, CarUiSettings.themeModeFlow.value, systemNight) != false
        val owner = HyperCarRepo.projectionOwner.value ?: return null
        val fix = WifiIap2Bridge.vehicleLocation.value?.takeIf { WifiIap2Bridge.ownsLocation(owner, it) }
        if (!motion.permits(fix, System.nanoTime() / 1_000_000L)) return null
        val now = SystemClock.elapsedRealtime()
        val notification = AmapNavigation.clusterRoute(now)
        val generation = AmapLinkNavigation.ownedRouteGeneration(now, notification) ?: return null
        // hudSnapshot also advances HUD state. Use only read-only route observations here.
        val link = AmapLinkNavigation.clusterRoute(now)
        val route = if (link.routeGeneration == generation) link else notification
        return amapProgress(route.cue, route.routeGeneration, route.guidanceAt, now, night)
    }

    fun poll(now: Long, page: CarTouchPage.Stamp, rebuilds: Long, output: MapPreview.ProjectionOutput, composite: Surface?,
             frame: Long?, screenOff: Boolean, current: () -> Boolean) {
        if (job?.isCompleted == false) return
        val map = output.backdrop ?: return
        val recording = HyperCarRepo.logRecording
        val lockedCard = if (recording && screenOff && !page.map) page.screenCycle else null
        val due = cadence.due(now, lockedCard) ?: return
        val source = map.input
        if (page != lastPage || lastOutput !== output.sampleToken || lastStream != rebuilds) {
            lastStream = rebuilds
            lastPage = page
            lastOutput = output.sampleToken
            diagnosticAt = 0L
            reported = null
            evidence.reset()
        }
        val diagnostic = recording && (now >= diagnosticAt || due == MapBackdropCadence.Sample.LOCKED_CARD)
        if (!map.repairable && !diagnostic) return
        if (diagnostic) diagnosticAt = now + 30_000
        job = scope.launch {
            try {
                fun valid() = isActive && SystemClock.uptimeMillis() - now in 0..1_500L &&
                    source.isValid && output === MapPreview.currentProjectionOutput() && current()
                val route = if (map.repairable) progress() else null
                val fresh = frame != null && frame > output.attachedAt && SystemClock.uptimeMillis() - frame in 0..2_000L
                if ((!diagnostic && (route == null || !fresh)) || !valid()) {
                    evidence.reset()
                    return@launch
                }
                suspend fun sample(surface: Surface?) = surface?.takeIf { it.isValid }?.let {
                    reader.readPixels(it, null, AmapBackdrop.WIDTH, AmapBackdrop.HEIGHT)
                }
                val pixels = sample(source)
                if (!valid()) return@launch evidence.reset()
                val shade = if (route != null) AmapBackdrop.classify(pixels) else null
                // A complete map must never be reattached because only the final composite is bad.
                val rendered = if (diagnostic || shade != null) sample(composite) else null
                if (!valid()) return@launch evidence.reset()
                val second = AmapBackdrop.classify(rendered)
                val confirmed = AmapBackdrop.agree(shade, second)
                val status = "source=${AmapBackdrop.describe(pixels)} candidate=${confirmed != null}"
                val detail = "provider=${map.provider.id} mode=${output.mode} displayId=${output.display.id} state=ON"
                if (diagnostic || reported != status) {
                    reported = status
                    val network = if (diagnostic || shade != null) defaultNetwork() else ""
                    if (!valid()) return@launch evidence.reset()
                    log("event=map_backdrop $detail $status composite=${AmapBackdrop.describe(rendered)} screenOff=$screenOff " +
                        "frameAgeMs=${frame?.let { now - it }} $network")
                }
                if (!fresh || route == null) return@launch evidence.reset()
                if (!evidence.observe(now, output.sampleToken, frame, route, confirmed)) return@launch
                fun admitted() = valid() && progress()?.route == route.route
                if (!admitted()) return@launch evidence.skipped()
                val result = MapPreview.redrawAmap(output, ::admitted)
                if (result == "busy" || result == "stale") evidence.skipped()
                if (isActive && current()) {
                    log("event=amap_backdrop_redraw $detail result=$result costMs=${SystemClock.uptimeMillis() - now}")
                }
            } catch (e: RuntimeException) {
                evidence.reset()
                if (isActive && reported != "error") {
                    reported = "error"
                    log("event=map_backdrop provider=${map.provider.id} error=${e.javaClass.simpleName}")
                }
            }
        }
    }

    // This is Android's default route, not proof of AMap tile connectivity. Never log SSIDs or addresses.
    private fun defaultNetwork(): String = runCatching {
        val cm = app.getSystemService(ConnectivityManager::class.java) ?: return "default=unknown"
        val active = cm.activeNetwork ?: return "default=none"
        val caps = cm.getNetworkCapabilities(active) ?: return "default=unknown"
        if (active != cm.activeNetwork) return "default=changed"
        "defaultWifi=${caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)} " +
            "vpn=${caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)} " +
            "validated=${caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)}"
    }.getOrDefault("default=unknown")
}
