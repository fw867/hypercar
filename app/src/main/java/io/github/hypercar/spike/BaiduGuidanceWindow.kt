package io.github.hypercar.spike

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.UiAutomation
import android.os.Build
import android.os.Looper
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityWindowInfo
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import org.json.JSONObject

/** UiAutomation has one owner. Map probes never queue, and yield between reads for WeChat. */
internal class WindowInspectionGate(private val wechatWaitMs: Long = 400) {
    private val available = Semaphore(1)
    private val wechatPending = AtomicBoolean()
    private val wechatGeneration = AtomicLong()

    fun map(read: (current: () -> Boolean) -> String?): String? {
        val generation = wechatGeneration.get()
        fun current() = !wechatPending.get() && generation == wechatGeneration.get()
        if (wechatPending.get() || !available.tryAcquire()) return null
        try {
            if (!current()) return null
            return read(::current)?.takeIf { current() }
        } finally {
            available.release()
        }
    }

    fun wechat(inspect: () -> Boolean): Boolean {
        if (!wechatPending.compareAndSet(false, true)) return false
        try {
            // A single slow window IPC can outlive the wait. Never revalidate that read.
            wechatGeneration.incrementAndGet()
            if (!available.tryAcquire(wechatWaitMs, TimeUnit.MILLISECONDS)) return false
            return try { inspect() } finally { available.release() }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return false
        } finally {
            wechatPending.set(false)
        }
    }
}

internal class BaiduGuidanceFields(private val window: Int) {
    companion object {
        const val PACKAGE = "com.baidu.BaiduMap"
        private const val PREFIX = "$PACKAGE:id/"
        private const val DIST = "nsdk_rg_v2_guide_panel_dist"
        private const val UNIT = "nsdk_rg_v2_guide_panel_dist_unit"
        private const val ROAD = "nsdk_rg_v2_guide_panel_road_name"
        private const val NEXT = "nsdk_rg_v2_guide_panel_next_road_name"
        private const val TURN = "nsdk_rg_v2_guide_panel_turn_icon"
        private const val TRIP = "bnav_rg_toolbox_remain_time_and_dist"
        private const val ARRIVAL = "bnav_rg_toolbox_arrive_time"
        private const val OLD_DIST = "bnav_rg_sg_after_meters_info"
        private const val OLD_UNIT = "bnav_rg_sg_after_label_info"
        private const val OLD_ROAD = "bnav_rg_sg_go_where_info"
        private val ids = setOf(DIST, UNIT, ROAD, NEXT, TURN, TRIP, ARRIVAL, OLD_DIST, OLD_UNIT, OLD_ROAD)
    }

    private val values = mutableMapOf<String, String>()

    fun collect(query: (String) -> Boolean): Boolean {
        fun read(key: String) = query(PREFIX + key)
        if (!read(TRIP)) return false
        val initial = values[TRIP] ?: return false
        if (initial.endsWith("小于1分钟") && !read(ARRIVAL)) return false
        if (!read(DIST)) return false
        if (DIST in values) {
            if (!read(UNIT) || !read(NEXT) || (NEXT !in values && !read(ROAD)) || !read(TURN)) return false
            if (NEXT !in values && ROAD !in values && TURN !in values) return false
        } else {
            if (!read(OLD_DIST) || OLD_DIST !in values || !read(OLD_UNIT) || !read(OLD_ROAD) ||
                OLD_ROAD !in values) return false
        }
        // A route can change without replacing the Activity or its accessibility window.
        values.remove(TRIP)
        return read(TRIP) && values[TRIP] == initial
    }

    fun accept(windowId: Int, pkg: String?, visible: Boolean, id: String?, read: (description: Boolean) -> CharSequence?): Boolean {
        if (windowId != window || pkg != PACKAGE) return false
        if (!visible || id == null || !id.startsWith(PREFIX)) return true
        val key = id.removePrefix(PREFIX)
        if (key !in ids) return true
        val raw = read(key == TURN) ?: return true
        if (raw.length > 128 || '\u0000' in raw) return false
        val value = raw.toString().trim()
        if (value.isEmpty()) return true
        return values.putIfAbsent(key, value)?.let { it == value } ?: true
    }

    fun json(): String? = if (values.isEmpty()) null else JSONObject(values).toString()
}

/** A single read on HyperCar's Baidu display. Never query the handset or a fallback window. */
internal object BaiduGuidanceWindow {
    fun target(id: Int, name: String) = id > 0 && name == "hypercar-map-baidu"

    fun read(id: Int, current: () -> Boolean): String? {
        if (id <= 0 || !current()) return null
        val type = UiAutomation::class.java
        val connection = Class.forName("android.app.UiAutomationConnection").getConstructor().newInstance()
        val automation = type.getConstructor(Looper::class.java, Class.forName("android.app.IUiAutomationConnection"))
            .newInstance(Looper.getMainLooper(), connection)
        val flags = UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES
        // Resolve both methods before starting. connectWithTimeout can throw after
        // creating a callback thread and registering with AccessibilityManager.
        val connect = type.getMethod("connectWithTimeout", Int::class.javaPrimitiveType, Long::class.javaPrimitiveType)
        val disconnect = type.getMethod("disconnect")
        if (!current()) return null
        try {
            connect.invoke(automation, flags, 350L)
            if (!current()) return null
            val info = automation.serviceInfo ?: return null
            info.flags = info.flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
                AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
            info.packageNames = arrayOf(BaiduGuidanceFields.PACKAGE)
            info.eventTypes = AccessibilityEvent.TYPE_WINDOWS_CHANGED
            automation.serviceInfo = info
            // Window registration can be asynchronous. Retry only an empty display, never a
            // different application or ambiguous windows. No subscription survives this read.
            repeat(6) { attempt ->
                if (attempt > 0 && current()) SystemClock.sleep(50)
                if (!current()) return null
                val windows = automation.windowsOnAllDisplays[id].orEmpty()
                if (windows.isEmpty()) return@repeat
                val window = application(windows, id) ?: return null
                val windowId = window.id
                if (!current()) return null
                val root = (if (Build.VERSION.SDK_INT >= 33) window.getRoot(0) else window.root) ?: return@repeat
                fun sameRoot() = root.windowId == windowId && root.packageName?.toString() == BaiduGuidanceFields.PACKAGE
                if (!sameRoot()) return null
                val fields = BaiduGuidanceFields(windowId)
                val complete = fields.collect { field ->
                    if (!current()) return@collect false
                    val nodes = root.findAccessibilityNodeInfosByViewId(field)
                    if (nodes.size > 8 || !current()) return@collect false
                    for (node in nodes) {
                        if (node.viewIdResourceName != field || !fields.accept(node.windowId,
                                node.packageName?.toString(), node.isVisibleToUser, field) {
                                if (it) node.contentDescription else node.text
                            }) return@collect false
                    }
                    true
                }
                if (!complete || !current() || !root.refresh() || !sameRoot() || !current() ||
                    application(automation.windowsOnAllDisplays[id].orEmpty(), id)?.id != windowId) return null
                return fields.json()
            }
            return null
        } finally {
            disconnect.invoke(automation)
        }
    }

    private fun application(windows: List<AccessibilityWindowInfo>, displayId: Int) =
        windows.singleOrNull { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
            ?.takeIf { it.id >= 0 && it.displayId == displayId && !it.isInPictureInPictureMode }
}
