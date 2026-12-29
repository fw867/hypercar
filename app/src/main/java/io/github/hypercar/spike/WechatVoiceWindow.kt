package io.github.hypercar.spike

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.UiAutomation
import android.os.Looper
import android.view.accessibility.AccessibilityNodeInfo
import java.util.concurrent.atomic.AtomicBoolean

/** One short inspection on the handset. Never open WeChat, inject keys or tap coordinates. */
internal object WechatVoiceWindow {
    private val busy = AtomicBoolean()

    fun inspect(caller: String, answer: Boolean, guard: IWechatClickGuard?, hangup: Boolean = false): Boolean {
        if ((!hangup && caller.isBlank()) || caller.length > 128 || !busy.compareAndSet(false, true)) return false
        try {
            val connection = Class.forName("android.app.UiAutomationConnection").getConstructor().newInstance()
            val type = UiAutomation::class.java
            val automation = type.getConstructor(Looper::class.java, Class.forName("android.app.IUiAutomationConnection"))
                .newInstance(Looper.getMainLooper(), connection)
            type.getMethod("connect", Int::class.javaPrimitiveType)
                .invoke(automation, UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
            try {
                val root = activeRoot(automation) ?: return false
                val id = root.windowId
                if (id < 0 || root.packageName?.toString() != WechatButtons.PACKAGE) return false
                if (hangup) {
                    if (guard == null || answer) return false
                    val end = endButton(root) ?: return false
                    if (!guard.isCurrent() || !root.refresh() || root.windowId != id ||
                        automation.windows.singleOrNull { it.isActive && it.isFocused }?.id != id) return false
                    val refreshed = endButton(root) ?: return false
                    return refreshed == end && guard.isCurrent() &&
                        refreshed.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                }
                val pair = findButtons(root, caller) ?: return false
                if (guard == null) return true
                // The app-side notification check can queue behind other main-thread work.
                // Resolve both buttons and the caller again before authorizing the actual click.
                return dispatchWechatButton(pair, answer, guard::isCurrent, {
                    if (root.refresh() && root.windowId == id && root.packageName?.toString() == WechatButtons.PACKAGE)
                        findButtons(root, caller) else null
                }) { target ->
                    val original = target.contentDescription.toString()
                    val active = automation.windows.singleOrNull { it.isActive && it.isFocused }
                    active?.id == id && target.refresh() && target.windowId == id &&
                        target.packageName?.toString() == WechatButtons.PACKAGE && clickable(target) &&
                        target.contentDescription?.toString() == original &&
                        target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                }
            } finally {
                type.getMethod("disconnect").invoke(automation)
            }
        } catch (_: Exception) {
            return false
        } finally {
            busy.set(false)
        }
    }

    private fun endButton(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val labels = listOf("挂断", "掛斷", "Hang up", "End call")
        return labels.flatMap { root.findAccessibilityNodeInfosByText(it) }.distinct().singleOrNull { node ->
            node.packageName?.toString() == WechatButtons.PACKAGE && node.windowId == root.windowId &&
                node.isVisibleToUser && node.isEnabled && node.isClickable &&
                labels.any { it.equals(node.contentDescription?.toString(), true) || it.equals(node.text?.toString(), true) }
        }
    }

    private fun findButtons(root: AccessibilityNodeInfo, caller: String): Pair<AccessibilityNodeInfo, AccessibilityNodeInfo>? {
        val id = root.windowId
        val buttons = WechatButtons<AccessibilityNodeInfo>(caller)
        // Query only the expected name and call-related labels. No general UI dumps.
        val labels = listOf(caller, "语音", "视频", "voice", "video", "接听", "接聽", "拒绝", "拒絕",
            "拒接", "accept", "answer", "reject", "decline")
        val seen = mutableSetOf<AccessibilityNodeInfo>()
        for (label in labels) {
            for (node in root.findAccessibilityNodeInfosByText(label)) {
                if (!seen.add(node) || !node.isVisibleToUser || node.windowId != id ||
                    node.packageName?.toString() != WechatButtons.PACKAGE) continue
                node.text?.let { buttons.label(it.toString()) }
                val description = node.contentDescription?.toString() ?: continue
                buttons.label(description)
                if (clickable(node)) buttons.button(node.packageName.toString(), description, node)
            }
        }
        return buttons.pair()
    }

    // Window IDs are specific to each automation connection. Resolve afresh for every tap.
    private fun activeRoot(automation: UiAutomation): AccessibilityNodeInfo? {
        val info = automation.serviceInfo ?: return null
        info.flags = info.flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        automation.serviceInfo = info
        repeat(5) { attempt ->
            if (attempt > 0) android.os.SystemClock.sleep(55)
            val window = automation.windows.singleOrNull { it.isActive && it.isFocused } ?: return@repeat
            window.root?.let { return it }
        }
        return null
    }

    private fun clickable(node: AccessibilityNodeInfo) = node.isVisibleToUser && node.isEnabled &&
        node.isClickable && node.className?.toString() == "android.widget.ImageButton"
}
