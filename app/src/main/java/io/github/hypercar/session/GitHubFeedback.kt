package io.github.hypercar.session

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import io.github.hypercar.R
import io.github.hypercar.headunit.HeadUnitProfiles
import io.github.hypercar.headunit.displayText
import io.github.hypercar.settings.SettingsStore
import java.net.URLEncoder

// Keep recent failures even when a long startup would exhaust the Issue body.
// Collect actual observations only. Absence of a log entry is not a timeout.
internal fun feedbackExcerpt(recent: List<String>): String {
    if (recent.isEmpty()) return ""
    // Select the tail after redaction. Truncating first could remove the marker but leave its bytes.
    val lines = recent.map(::redactIap2Log)
    val stages = linkedMapOf<String, Int>()
    val markers = listOf("CORE-OWNER: start", "CARWITH-HS: waiting", "CARWITH-START: stage=channels_ready",
        "CARWITH-START: stage=video_start_written", "CARWITH-START: stage=video_packet",
        "CARWITH-START: stage=configured_sync", "CARWITH-START: stage=tcp_written",
        "CARUI-START:", "ACTIVATION: RECORD", "MODES: initial resource", "VIDEO-FEEDBACK:", "PIPELINE#", "ATTEMPT#")
    // A new connection attempt may fail before it starts a core.
    var from = lines.indexOfLast { "===== HyperCar 启动" in it }.coerceAtLeast(0)
    var attempt: String? = null
    for (i in from..lines.lastIndex) {
        val line = lines[i]
        if ("CORE-OWNER: start" in line) {
            from = i
            attempt = line.substringAfter(" attempt=", "").takeWhile { it.isDigit() }
        } else if ("CARUI-START: attempt=" in line) {
            // Recording can begin mid-session, after the core start has already passed.
            val id = line.substringAfter("CARUI-START: attempt=").takeWhile { it.isDigit() }
            if (id.isNotEmpty() && attempt != id) {
                if (attempt != null) from = i
                attempt = id
            }
        } else if ("ATTEMPT#" in line) {
            val id = line.substringAfter("ATTEMPT#").takeWhile { it.isDigit() }
            if (attempt != id) from = i
            attempt = id
        }
    }
    var remaining = 32_000
    var tail = lines.size
    for (i in lines.lastIndex downTo from) {
        val line = lines[i]
        if (remaining > 0) {
            tail = i
            remaining -= line.length + 1
        }
        val key = markers.firstOrNull { line.contains(it) }
        if (key != null) stages.putIfAbsent(key, i)
        if (key == markers.first() || line.contains("===== HyperCar 启动")) break
    }
    // Keep the preceding handshake in the raw tail even though it is outside the core session.
    while (remaining > 0 && tail > 0) remaining -= lines[--tail].length + 1
    return buildString {
        appendLine("===== HyperCar startup / observed =====")
        stages.values.sorted().forEach { appendLine(lines[it].take(850)) }
        appendLine("===== Recent log / TXT: Downloads/HyperCar =====")
        if (tail > 0 || remaining < 0) appendLine("…")
        for (i in tail until lines.size) {
            val line = lines[i]
            appendLine(if (i == tail && remaining < 0) line.takeLast((line.length + remaining).coerceAtLeast(0)) else line)
        }
    }
}

// The URL contains only the template. The full log stays in Downloads/HyperCar.
object GitHubFeedback {

    /** 反馈目标仓库。 */
    const val REPO = "fw867/hypercar"

    /** `issues/new` 基础地址。 */
    const val NEW_ISSUE_URL = "https://github.com/$REPO/issues/new"

    /**
     * 预填 URL 的安全长度。GitHub 侧没有公开的硬限制，但 8KB 以上的 URL 在部分浏览器/
     * WebView/GitHub App 里会被截断或拒绝，这里留足余量。
     */
    /**
     * 预填 URL 的安全长度。
     *
     * **实测（2026-10-25，`Invoke-WebRequest` 对 `…/issues/new?title=…&body=…` 探边）**：
     * URL ≈ 6.9k 字符仍然正常（302 到登录页），**≈ 7.1k 起 GitHub 直接 500**
     * （就是页面上那句 "Looks like something went wrong!"）。
     * 而且未登录时会先跳 `login?return_to=<整条 URL 再做一次百分号编码>`，等于翻倍；
     * 所以这里压到 **2.2k**（登录往返后 ~4.4k，仍远低于 7k），正文只留环境与现象，
     * 摘要走剪贴板，完整日志走 .txt 附件。
     */
    private const val MAX_URL_CHARS = 2_200

    /** 准备好的一次反馈。 */
    data class Prepared(
        /** 可直接用浏览器打开的预填 Issue 地址。 */
        val url: String,
        /** 复制到剪贴板的内容（限长日志 + 环境块）。 */
        val clipboard: String,
        /** 预填 URL 的长度（排查"又 500 了"时能直接看出来）。 */
        val urlChars: Int,
    )

    /**
     * 组装反馈内容：标题、环境块、剪贴板摘要。
     *
     * **正文里不放日志**：一条中文日志行 URL 编码后要 ~500 字符，塞两行就把预算吃光，
     * 而且 7k 以上直接 500。日志走剪贴板 + 导出的 .txt 附件，正文只留环境与现象。
     *
     * @param logs 诊断页当前持有的日志（**旧 → 新**顺序，与页面显示相反）。
     */
    fun prepare(
        context: Context,
        logs: List<String>,
    ): Prepared {
        val profile = HeadUnitProfiles.current()
        val car = SettingsStore.targetCarName?.takeIf { it.isNotBlank() } ?: profile.displayText(context).label
        val version = DeviceInfo.appVersion(context)
        val model = "${Build.MANUFACTURER} ${Build.MODEL}"
        val device = DeviceInfo.systemSummary(context)
        val title = context.getString(R.string.phone_feedback_title, model, car, version)
            .replace('\n', ' ')
            .take(100)

        val body = context.getString(R.string.phone_feedback_body, version, device, car, profile.id)
        val fullUrl = "$NEW_ISSUE_URL?title=${encode(title)}&body=${encode(body)}"
        // 防御：自定义 ROM 的 Build.DISPLAY/INCREMENTAL 可能特别长，超过预算就退化成最短正文
        // （GitHub 在 ~7.1k 会 500，这里宁可少写环境，也不能让按钮点了报错）。
        val url =
            if (fullUrl.length <= MAX_URL_CHARS) {
                fullUrl
            } else {
                val compactDevice = context.getString(R.string.phone_feedback_compact_device,
                    model, Build.VERSION.RELEASE, Build.VERSION.SDK_INT)
                val compact = context.getString(R.string.phone_feedback_compact_body,
                    version, compactDevice, car, profile.id)
                "$NEW_ISSUE_URL?title=${encode(title)}&body=${encode(compact)}"
            }

        val clipboard =
            buildString {
                appendLine(context.getString(R.string.phone_feedback_environment_summary, version, device))
                appendLine(context.getString(R.string.phone_feedback_target, car, profile.id))
                appendLine("—".repeat(24))
                append(feedbackExcerpt(logs))
            }

        return Prepared(url = url, clipboard = clipboard, urlChars = url.length)
    }

    /** 用系统浏览器/ GitHub App 打开预填地址；返回是否成功拉起（没有可用应用时为 false）。 */
    fun open(
        context: Context,
        url: String,
    ): Boolean =
        runCatching {
            context.startActivity(
                Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }.isSuccess

    /**
     * 百分号编码。空格用 `%20` 而不是 `+`：`+` 在 query 里虽然等价于空格，
     * 但 GitHub 预填/部分浏览器会把 `+` 原样显示在正文里（预填后满屏加号）。
     */
    private fun encode(text: String): String = URLEncoder.encode(text, "UTF-8").replace("+", "%20")
}
