package io.github.hypercar.update

import android.content.Context
import io.github.hypercar.BuildConfig
import io.github.hypercar.session.HyperCarRepo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * 自动更新：读 GitHub Releases API 比较版本。
 *
 * 本地和 CI 均读取 version.properties，Release tag 为 v<versionName>。
 * 显示版本和安装编号独立递增；更新比较使用显示版本，不从版本名推算安装编号。
 * 重复开发构建保留当前版本，发布新代码前统一升级版本文件。
 *
 * 不引第三方 HTTP/JSON 依赖：`HttpURLConnection` + `org.json` 足够，
 * 也避免为了一个检查功能把 APK 撑大（本项目刚把体积压到 3.3MB）。
 */
data class ReleaseInfo(
    val tag: String,
    val version: String,
    val notes: String,
    val pageUrl: String,
    val apkUrl: String?,
    val apkSize: Long,
    val publishedAt: String,
    val sha256: String? = null,
) {
    // CI puts one commit subject per bullet before the comparison and APK sections.
    internal fun updateTitles(): List<String> {
        val lines = notes.lineSequence().map(String::trim).dropWhile { it.isBlank() || it.startsWith('#') }
        val type = Regex("""^(?:feat|fix|perf|refactor|chore|docs|test|build|ci|style|revert)(?:\([^)]*\))?!?[:：]\s*""",
            RegexOption.IGNORE_CASE)
        val link = Regex("""\[([^]]+)]\(https?://[^)]+\)""")
        val change = Regex("""^[-*+]\s+""")
        return lines.takeWhile { change.containsMatchIn(it) }
            .map { line ->
                line.replaceFirst(change, "").substringBeforeLast(" ([")
                    .replace(link, "$1").replace("**", "").replace("`", "").trim()
                    .replaceFirst(type, "").trim()
            }
            .filter { it.isNotBlank() }.distinct().toList()
    }
}

sealed interface UpdateUiState {
    data object Idle : UpdateUiState
    data object Checking : UpdateUiState
    data class UpToDate(val latest: String) : UpdateUiState
    data class Available(val info: ReleaseInfo) : UpdateUiState
    data class Failed(val message: String) : UpdateUiState
}

/** Main-thread state shared by the About page and foreground starts. */
internal class UpdateChecks {
    private val resultState = MutableStateFlow<UpdateUiState>(UpdateUiState.Idle)
    private val offer = MutableStateFlow<ReleaseInfo?>(null)
    val state = resultState.asStateFlow()
    val pending = offer.asStateFlow()
    private var startupRequested = false

    fun begin(startup: Boolean): Boolean {
        if (startup && pending.value != null) return false
        if (startup) startupRequested = true
        if (state.value == UpdateUiState.Checking) return false
        resultState.value = UpdateUiState.Checking
        return true
    }

    fun disableStartup() {
        startupRequested = false
        offer.value = null
    }

    fun take(info: ReleaseInfo) = offer.compareAndSet(info, null)

    // Start the six-hour cooldown only when there is no reminder left to deliver.
    fun finish(result: UpdateUiState, previousTag: String?): Boolean {
        resultState.value = result
        // A manual refresh can finish while a startup reminder is queued behind
        // the installer. Refresh that reminder, but never recreate a consumed one.
        val startup = startupRequested
        startupRequested = false
        if (!startup && offer.value == null) return false
        when (result) {
            is UpdateUiState.Available ->
                offer.value = result.info.takeIf { UpdateCenter.shouldOffer(it.version, previousTag) }
            is UpdateUiState.UpToDate -> offer.value = null
            else -> return false
        }
        return startup && offer.value == null
    }
}

object UpdateCenter {

    private const val API = "https://api.github.com/repos/fw867/hypercar/releases/latest"
    private const val PREFS = "hypercar_update"
    private const val KEY_LAST_CHECK = "last_auto_check_at"
    private const val KEY_DISMISSED = "dismissed_tag"
    private const val KEY_STARTUP = "check_on_startup"

    /** 自动检查间隔：6 小时（手动检查不受限）。 */
    private const val AUTO_CHECK_INTERVAL_MS = 6 * 60 * 60 * 1000L

    private val checks = UpdateChecks()
    val state: StateFlow<UpdateUiState> = checks.state
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    internal val startupOffer: StateFlow<ReleaseInfo?> = checks.pending

    /** 当前安装版本（来自共享版本文件）。 */
    val currentVersion: String get() = BuildConfig.VERSION_NAME

    val currentBuild: Int get() = BuildConfig.VERSION_CODE

    fun startupEnabled(context: Context) = prefs(context).getBoolean(KEY_STARTUP, true)

    fun setStartupEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_STARTUP, enabled).apply()
        if (!enabled) checks.disableStartup()
    }

    internal fun due(enabled: Boolean, last: Long, now: Long) =
        enabled && (last <= 0 || now < last || now - last >= AUTO_CHECK_INTERVAL_MS)

    internal fun shouldOffer(version: String, previousTag: String?) =
        previousTag.isNullOrBlank() || isNewer(version, previousTag.trimStart('v', 'V'))

    // Only a foreground UI consumes an offer. Reuse the old "later" key for upgrades.
    internal fun takeStartupOffer(context: Context, info: ReleaseInfo): Boolean {
        if (!checks.take(info) || !startupEnabled(context)) return false
        val prefs = prefs(context)
        if (!shouldOffer(info.version, prefs.getString(KEY_DISMISSED, null))) return false
        prefs.edit().putString(KEY_DISMISSED, info.tag).putLong(KEY_LAST_CHECK, System.currentTimeMillis()).apply()
        HyperCarRepo.log("UPDATE: 启动提醒已显示 ${info.tag}")
        return true
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** Share one check across tab changes. A manual check only updates the About page. */
    fun check(context: Context, startup: Boolean = false) {
        val app = context.applicationContext
        val prefs = prefs(app)
        if (startup) {
            val enabled = startupEnabled(app)
            val last = prefs.getLong(KEY_LAST_CHECK, 0L)
            val now = System.currentTimeMillis()
            if (!due(enabled, last, now)) {
                HyperCarRepo.log(if (enabled) "UPDATE: 自动检查间隔未到，距上次 ${(now - last) / 60000} 分钟" else "UPDATE: 启动检查已关闭")
                return
            }
        }
        if (!checks.begin(startup)) return
        scope.launch {
            val result = load(app)
            val previous = prefs.getString(KEY_DISMISSED, null)
            if (checks.finish(result, previous)) {
                prefs.edit().putLong(KEY_LAST_CHECK, System.currentTimeMillis()).apply()
            }
            val outcome = when (result) {
                is UpdateUiState.Available -> "latest=${result.info.version} seen=$previous pending=${startupOffer.value?.tag}"
                is UpdateUiState.UpToDate -> "latest=${result.latest} 无需升级"
                is UpdateUiState.Failed -> "检查失败 ${result.message.take(120)}"
                else -> return@launch
            }
            HyperCarRepo.log("UPDATE: startup=$startup current=$currentVersion $outcome")
        }
    }

    private suspend fun load(context: Context): UpdateUiState =
        try {
            val latest = fetchLatest(context)
            when {
                latest == null -> UpdateUiState.Failed("仓库还没有发布任何 Release")
                isNewer(latest.version, currentVersion) -> UpdateUiState.Available(latest)
                else -> UpdateUiState.UpToDate(latest.version)
            }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            UpdateUiState.Failed(e.message ?: "检查失败")
        }

    private suspend fun fetchLatest(context: Context): ReleaseInfo? = withContext(Dispatchers.IO) {
        // 会话期间进程被绑到车机热点（无外网）——必须挑一条真有外网的网络，
        // 否则「检查更新」100% 失败（2026-10-25 验证）。
        val conn = io.github.hypercar.net.InternetRoute.open(context, API).apply {
            requestMethod = "GET"
            setRequestProperty("Accept", "application/vnd.github+json")
            // GitHub 要求带 User-Agent，否则 403
            setRequestProperty("User-Agent", "HyperCar/${BuildConfig.VERSION_NAME}")
        }
        try {
            val code = conn.responseCode
            if (code == 404) return@withContext null
            if (code == 403) {
                // 未认证请求 60 次/小时；超限时给出可读提示
                throw IllegalStateException("GitHub API 限流（稍后再试）")
            }
            if (code !in 200..299) throw IllegalStateException("GitHub 返回 HTTP $code")

            parseRelease(JSONObject(conn.inputStream.bufferedReader().use { it.readText() }))
        } finally {
            conn.disconnect()
        }
    }

    internal fun parseRelease(json: JSONObject): ReleaseInfo? {
        val tag = json.optString("tag_name")
        val expected = releaseAsset(tag, 0, null) ?: return null
        val apk = json.optJSONArray("assets")?.let { assets ->
            (0 until assets.length()).asSequence().mapNotNull(assets::optJSONObject)
                .firstOrNull { it.optString("name") == expected.apkUrl?.substringAfterLast('/') &&
                    it.optString("browser_download_url") == expected.apkUrl }
        }
        return expected.copy(notes = json.optString("body").trim(), publishedAt = json.optString("published_at"),
            apkUrl = apk?.let { expected.apkUrl }, apkSize = apk?.optLong("size") ?: 0L,
            sha256 = apk?.optString("digest")?.takeIf { it.isNotBlank() && it != "null" }?.removePrefix("sha256:"))
    }

    internal fun releaseAsset(tag: String, size: Long, hash: String?): ReleaseInfo? {
        if (!tag.matches(Regex("""[vV]?\d+(\.\d+){1,4}"""))) return null
        val version = tag.trimStart('v', 'V')
        val base = "https://github.com/fw867/hypercar/releases"
        val name = "HyperCar-$version-release.apk"
        val url = "$base/download/$tag/$name"
        return ReleaseInfo(tag, version, "", "$base/tag/$tag", url, size, "", hash)
    }

    /**
     * 版本比较：按 `.` 拆段做数值比较，缺失段按 0 处理（`0.1.0` < `0.1.0.42`）。
     * 非数字后缀（如 `-beta`）忽略，只比较数字段。
     */
    fun isNewer(latest: String, current: String): Boolean {
        fun segments(v: String) = v.split('.', '-', '+')
            .mapNotNull { it.takeWhile(Char::isDigit).toIntOrNull() }
        val a = segments(latest)
        val b = segments(current)
        for (i in 0 until maxOf(a.size, b.size)) {
            val x = a.getOrElse(i) { 0 }
            val y = b.getOrElse(i) { 0 }
            if (x != y) return x > y
        }
        return false
    }

}
