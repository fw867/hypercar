package io.github.hypercar.carui

import android.view.View
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import kotlin.math.roundToInt

internal data class UiLimits(val enabled: Boolean = false, val elements: Set<String> = emptySet()) {
    val musicLists get() = "musicLists" in elements
    val nonMusicLists get() = "nonMusicLists" in elements
    // External app surfaces can already contain a keyboard/list when restrictions arrive.
    val blockMapApp get() = "softKeyboard" in elements || nonMusicLists || "japanMaps" in elements
    val blockMusicApp get() = "softKeyboard" in elements || musicLists || nonMusicLists
    val blockPhoneApp get() = "softPhoneKeypad" in elements || "softKeyboard" in elements || nonMusicLists

    fun allowsProjection(packageName: String, dialer: String?): Boolean = when {
        packageName == dialer -> !blockPhoneApp
        MusicApps.isKnownPlayer(packageName) -> !blockMusicApp
        ShortVideoApps.isSupported(packageName) -> !nonMusicLists && "softKeyboard" !in elements
        // A user-selected launcher entry can expose any of the restricted controls.
        else -> elements.isEmpty()
    }
}

internal enum class CarUiDestination { MAPS, MUSIC, NOW_PLAYING, PHONE }

internal data class ReceiverFocus(val rect: DisplayRect, val direction: Int, val width: Int, val height: Int) {
    fun onCanvas(w: Int, h: Int): DisplayRect {
        fun x(pixel: Int) = (pixel.toDouble() * w / width).roundToInt()
        fun y(pixel: Int) = (pixel.toDouble() * h / height).roundToInt()
        return DisplayRect(x(rect.x), y(rect.y), x(rect.right) - x(rect.x), y(rect.bottom) - y(rect.y))
    }

    fun <T> target(buttons: Map<T, DisplayRect>, w: Int, h: Int): T? {
        val origin = onCanvas(w, h)
        val x = origin.x + origin.width / 2.0
        val y = origin.y + origin.height / 2.0
        return when (direction) {
            View.FOCUS_FORWARD -> buttons.keys.firstOrNull()
            View.FOCUS_BACKWARD -> buttons.keys.lastOrNull()
            else -> buttons.entries.filter { (_, b) ->
                when (direction) {
                    View.FOCUS_UP -> b.y < origin.bottom
                    View.FOCUS_DOWN -> b.bottom > origin.y
                    View.FOCUS_LEFT -> b.x < origin.right
                    View.FOCUS_RIGHT -> b.right > origin.x
                    else -> false
                }
            }.minByOrNull { (_, b) -> kotlin.math.hypot(b.x + b.width / 2.0 - x, b.y + b.height / 2.0 - y) }?.key
        }
    }

    companion object {
        fun directionForHeading(heading: Int): Int? = when (heading) {
            1 -> View.FOCUS_UP
            2 -> View.FOCUS_DOWN
            4 -> View.FOCUS_LEFT
            8 -> View.FOCUS_RIGHT
            16 -> View.FOCUS_FORWARD
            32 -> View.FOCUS_BACKWARD
            else -> null
        }

        fun from(p: JSONObject): ReceiverFocus? {
            fun number(key: String) = (p.opt(key) as? Number)?.toLong()?.takeIf { it in -65535L..65535L }?.toInt()
            val direction = number("focusHeading")?.let(::directionForHeading) ?: return null
            val rect = DisplayRect(number("originXPixels") ?: return null, number("originYPixels") ?: return null,
                number("widthPixels")?.takeIf { it >= 0 } ?: return null,
                number("heightPixels")?.takeIf { it >= 0 } ?: return null)
            return ReceiverFocus(rect, direction, number("displayWidth")?.takeIf { it > 0 } ?: return null,
                number("displayHeight")?.takeIf { it > 0 } ?: return null)
        }
    }
}

internal data class UiRequest<T>(val sequence: Long, val value: T)
internal data class ReceiverUiState(
    val session: Long = 0,
    val screenOwned: Boolean? = null,
    val allowsFocusTransfer: Boolean = true,
    val phoneFocus: Boolean? = null,
    val focusToken: Long = 0,
    val legacyNight: Boolean? = null,
    val uiNight: Boolean? = null,
    val mapNight: Boolean? = null,
    val limits: UiLimits = UiLimits(),
    val electronicTollCollectionActive: Boolean? = null,
    val navigationAidedDrivingActive: Boolean? = null,
    val destination: CarUiDestination? = null,
    val route: UiRequest<CarUiDestination>? = null,
    val focus: UiRequest<ReceiverFocus>? = null,
    // A borrow/return or restriction/unrestriction can finish before Compose gets a frame.
    val mediaVisibilityRevision: Long = 0,
) {
    val effectiveUiNight get() = uiNight ?: legacyNight
    val effectiveMapNight get() = mapNight ?: legacyNight

    // A restricted menu yields its space immediately on every layout. The
    // separate blockMapApp check still gates touch until restrictions lift.
    fun showsDesktopMap(menuOpen: Boolean, expandedPane: Boolean): Boolean =
        !expandedPane && (!menuOpen || limits.nonMusicLists) &&
            (destination == null || destination == CarUiDestination.MAPS)
}

internal open class ReceiverUiStore {
    private val current = MutableStateFlow(ReceiverUiState())
    val state = current.asStateFlow()
    private var sequence = 0L

    private fun publish(next: ReceiverUiState) {
        val old = current.value
        current.value = if (old.limits != next.limits || old.screenOwned != next.screenOwned ||
            old.destination != next.destination || old.route != next.route) {
            next.copy(mediaVisibilityRevision = old.mediaVisibilityRevision + 1)
        } else next
    }

    @Synchronized fun handle(kind: String, payload: String, externalSource: Boolean = false) {
        // External sources own primary navigation/focus. Their instrument
        // renderer still consumes receiver restrictions from this session.
        if (externalSource && kind != "setLimitedUI" && kind != "updateVehicleInformation") return
        val p = runCatching { JSONObject(payload) }.getOrNull() ?: return
        val old = current.value
        val next = when (kind) {
            "updateVehicleInformation" -> old.copy(
                electronicTollCollectionActive = p.opt("ElectronicTollCollection") as? Boolean ?: old.electronicTollCollectionActive,
                navigationAidedDrivingActive = p.opt("NavigationAidedDriving") as? Boolean ?: old.navigationAidedDrivingActive,
            )
            "uiAppearanceUpdate" -> old.copy(uiNight = p.opt("night") as? Boolean ?: return)
            "mapAppearanceUpdate" -> old.copy(mapNight = p.opt("night") as? Boolean ?: return)
            "setLimitedUI" -> {
                val enabled = p.opt("limitedUI") as? Boolean ?: return
                val array = p.optJSONArray("limitedUIElements")
                val elements = if (enabled && array != null) buildSet {
                    for (index in 0 until array.length()) {
                        val name = array.optString(index)
                        if (name in limitedElements) add(name)
                    }
                } else emptySet()
                old.copy(limits = UiLimits(enabled, elements))
            }
            "requestUI" -> {
                if (old.screenOwned == false) return
                val destination = when (p.optString("url")) {
                    "maps:" -> CarUiDestination.MAPS
                    "music:" -> CarUiDestination.MUSIC
                    "nowplaying:" -> CarUiDestination.NOW_PLAYING
                    "mobilephone:" -> CarUiDestination.PHONE
                    else -> return
                }
                old.copy(route = UiRequest(++sequence, destination), focus = null)
            }
            "focusOwner" -> {
                val phone = p.opt("phone") as? Boolean ?: return
                val token = (p.opt("token") as? Number)?.toLong()?.takeIf { it > old.focusToken } ?: return
                old.copy(phoneFocus = phone, focusToken = token, focus = null)
            }
            "accessoryGiveFocus" -> {
                if (old.screenOwned == false || old.phoneFocus == false || !old.allowsFocusTransfer) return
                old.copy(focus = UiRequest(++sequence, ReceiverFocus.from(p) ?: return))
            }
            "screenOwned" -> when (p.opt("owned") as? Boolean) {
                true -> old.copy(screenOwned = true)
                false -> old.copy(screenOwned = false, route = null, focus = null, phoneFocus = null)
                null -> return
            }
            else -> return
        }
        publish(next)
    }

    fun offerFocus(rect: DisplayRect, canvasWidth: Int, canvasHeight: Int, heading: Int): Boolean {
        val receiver = state.value
        val layout = CarDisplayLayout.state.value ?: return false
        if (receiver.phoneFocus != true || receiver.screenOwned == false || !receiver.allowsFocusTransfer ||
            canvasWidth <= 0 || canvasHeight <= 0) return false
        val bounds = rect.intersect(DisplayRect(0, 0, canvasWidth, canvasHeight)) ?: return false
        fun x(pixel: Int) = (pixel.toDouble() * layout.width / canvasWidth).roundToInt()
        fun y(pixel: Int) = (pixel.toDouble() * layout.height / canvasHeight).roundToInt()
        val w = x(bounds.right) - x(bounds.x)
        val h = y(bounds.bottom) - y(bounds.y)
        return w > 0 && h > 0 && io.github.hypercar.core.RustCoreBridge.nativeOfferFocus(
            receiver.focusToken, x(bounds.x), y(bounds.y), w, h, heading)
    }

    @Synchronized fun consumeRoute(request: UiRequest<CarUiDestination>): Boolean {
        if (current.value.route != request) return false
        publish(current.value.copy(route = null, destination = request.value))
        return true
    }

    @Synchronized fun showDestination(destination: CarUiDestination?) {
        publish(current.value.copy(destination = destination))
    }

    @Synchronized fun consumeFocus(request: UiRequest<ReceiverFocus>): Boolean {
        if (current.value.focus != request) return false
        current.value = current.value.copy(focus = null)
        return true
    }

    @Synchronized fun setFocusTransferAllowed(allowed: Boolean) {
        val old = current.value
        current.value = old.copy(allowsFocusTransfer = allowed, focus = old.focus.takeIf { allowed })
    }

    @Synchronized fun setLegacyNight(night: Boolean) {
        current.value = current.value.copy(legacyNight = night)
    }

    @Synchronized fun reset() { current.value = ReceiverUiState(session = current.value.session + 1) }

    private val limitedElements = setOf("softKeyboard", "softPhoneKeypad", "musicLists", "nonMusicLists", "japanMaps")
}

internal object CarReceiverUi : ReceiverUiStore()
