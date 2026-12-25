package io.github.hypercar.voice

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.ContactsContract
import androidx.core.content.ContextCompat
import io.github.hypercar.carui.CarCallAction
import io.github.hypercar.carui.CarCallPopup
import io.github.hypercar.carui.MapController
import io.github.hypercar.carui.MapController.VoiceMapResult
import io.github.hypercar.carui.MusicBridge

sealed interface CarVoiceIntent {
    data class Navigate(val destination: String) : CarVoiceIntent
    data object NavigateHome : CarVoiceIntent
    data object NavigateWork : CarVoiceIntent
    data object StopNavigation : CarVoiceIntent

    data object MusicPlay : CarVoiceIntent
    data object MusicPause : CarVoiceIntent
    data object MusicNext : CarVoiceIntent
    data object MusicPrevious : CarVoiceIntent
    data class MusicSearch(val query: String) : CarVoiceIntent

    data class CallContact(val name: String) : CarVoiceIntent
    data class CallNumber(val number: String) : CarVoiceIntent
    data object AnswerCall : CarVoiceIntent
    data object HangupCall : CarVoiceIntent

    data class Unknown(val rawText: String) : CarVoiceIntent
}

data class VoiceActionResult(
    val handled: Boolean,
    val spokenReply: String,
) {
    // A model cannot know whether the selected provider navigated or only opened search.
    internal fun replyFor(intent: CarVoiceIntent, suggestion: String?): String = when (intent) {
        is CarVoiceIntent.Navigate, CarVoiceIntent.NavigateHome, CarVoiceIntent.NavigateWork,
        CarVoiceIntent.StopNavigation -> spokenReply
        else -> suggestion?.takeIf { it.isNotBlank() } ?: spokenReply
    }
}

/**
 * Pure local automotive intent parser for the self-rendered CarUI voice assistant.
 * Runs offline in <1 ms before any cloud LLM fallback is consulted.
 */
object CarVoiceIntentRouter {
    private val trailingPunctuation = Regex("[\\s。！!？?，,；;：:]+$")
    private val leadingPolite = Regex("^(?:请帮我|帮我|请|麻烦|给我|我想|我要|小度|小爱|嘿|你好)[，,\\s]*")

    private val stopNavKeywords = setOf(
        "结束导航", "退出导航", "停止导航", "关闭导航", "取消导航", "别导航了",
        "stop navigation", "cancel navigation", "end navigation",
    )
    private val homeNavKeywords = setOf(
        "回家", "导航回家", "带我回家", "去家", "导航去家", "回我家",
        "navigate home", "go home", "take me home", "drive home",
    )
    private val workNavKeywords = setOf(
        "去公司", "导航去公司", "去上班", "导航到公司", "回公司", "去单位",
        "navigate to work", "go to work", "drive to work",
    )
    private val navZhRegex = Regex("^(?:开启导航到|开启导航去|开始导航到|开始导航去|导航到|导航去|导航|带我去|去一下|开车去|去)(.+)$")
    private val navEnRegex = Regex("(?i)^(?:navigate to|directions to|take me to|drive to|go to)\\s+(.+)$")

    private val nextTrackKeywords = setOf(
        "下一首", "切歌", "换一首", "下一曲", "跳过", "下一首歌",
        "next", "next song", "next track", "skip", "skip track",
    )
    private val prevTrackKeywords = setOf(
        "上一首", "上一曲", "前一首", "上一首歌",
        "previous", "previous song", "previous track", "last song",
    )
    private val pauseMusicKeywords = setOf(
        "暂停", "暂停音乐", "暂停播放", "停止播放", "停止音乐", "别放了", "关掉音乐", "关闭音乐",
        "pause", "pause music", "stop music", "stop playing",
    )
    private val playMusicKeywords = setOf(
        "播放", "继续播放", "恢复播放", "播放音乐", "继续听歌", "放首歌", "来首歌", "听歌", "放音乐",
        "play", "resume", "resume music", "play music",
    )
    private val playSearchZhRegex = Regex("^(?:播放|放一首|放首|来一首|来首|听一首|听)(.+)$")
    private val playSearchEnRegex = Regex("(?i)^play\\s+(.+)$")

    private val answerCallKeywords = setOf(
        "接听", "接电话", "接听电话", "接一下", "接起来",
        "answer", "answer call", "pick up",
    )
    private val hangupCallKeywords = setOf(
        "挂断", "挂电话", "挂断电话", "挂掉", "结束通话",
        "hang up", "end call", "decline",
    )
    private val callZhRegex = Regex("^(?:打电话给|拨打电话给|拨打|打给|呼叫|给)(.+?)(?:打电话|打个电话)?$")
    private val callEnRegex = Regex("(?i)^(?:call|dial|phone)\\s+(.+)$")

    fun parse(rawText: String): CarVoiceIntent {
        val cleaned = rawText.trim().replace(trailingPunctuation, "")
        if (cleaned.isBlank()) return CarVoiceIntent.Unknown(rawText)
        val normalized = cleaned.replace(leadingPolite, "").trim()
        val lower = normalized.lowercase()

        // 1. Phone (check answer/hangup first because they are short and time-critical)
        if (lower in answerCallKeywords) return CarVoiceIntent.AnswerCall
        if (lower in hangupCallKeywords) return CarVoiceIntent.HangupCall

        // 2. Navigation
        if (lower in stopNavKeywords) return CarVoiceIntent.StopNavigation
        if (lower in homeNavKeywords) return CarVoiceIntent.NavigateHome
        if (lower in workNavKeywords) return CarVoiceIntent.NavigateWork

        // 3. Music transport
        if (lower in nextTrackKeywords) return CarVoiceIntent.MusicNext
        if (lower in prevTrackKeywords) return CarVoiceIntent.MusicPrevious
        if (lower in pauseMusicKeywords) return CarVoiceIntent.MusicPause
        if (lower in playMusicKeywords) return CarVoiceIntent.MusicPlay

        // 4. Call contact / number
        val callTarget = callZhRegex.matchEntire(normalized)?.groupValues?.get(1)?.trim()
            ?: callEnRegex.matchEntire(normalized)?.groupValues?.get(1)?.trim()
        if (!callTarget.isNullOrBlank()) {
            val digits = callTarget.filter { it.isDigit() || it == '+' }
            val nonPhoneChars = callTarget.filter { !it.isDigit() && it != '+' && it != '-' && !it.isWhitespace() }
            if (digits.length >= 3 && nonPhoneChars.isEmpty()) {
                return CarVoiceIntent.CallNumber(digits)
            }
            return CarVoiceIntent.CallContact(callTarget)
        }

        // 5. Navigate to destination
        val navDest = navZhRegex.matchEntire(normalized)?.groupValues?.get(1)?.trim()
            ?: navEnRegex.matchEntire(normalized)?.groupValues?.get(1)?.trim()
        if (!navDest.isNullOrBlank() && navDest.length >= 2) {
            return when (navDest.lowercase()) {
                "家", "我家", "home" -> CarVoiceIntent.NavigateHome
                "公司", "单位", "work" -> CarVoiceIntent.NavigateWork
                else -> CarVoiceIntent.Navigate(navDest)
            }
        }

        // 6. Music search
        val musicQuery = playSearchZhRegex.matchEntire(normalized)?.groupValues?.get(1)?.trim()
            ?: playSearchEnRegex.matchEntire(normalized)?.groupValues?.get(1)?.trim()
        if (!musicQuery.isNullOrBlank()) {
            val qLower = musicQuery.lowercase()
            if (qLower == "音乐" || qLower == "歌" || qLower == "music") return CarVoiceIntent.MusicPlay
            return CarVoiceIntent.MusicSearch(musicQuery)
        }

        return CarVoiceIntent.Unknown(cleaned)
    }

    fun fromLlmAction(action: String, argument: String?): CarVoiceIntent? = when (action.trim().lowercase()) {
        "navigate" -> argument?.trim()?.takeIf { it.isNotBlank() }?.let { CarVoiceIntent.Navigate(it) }
        "navigate_home" -> CarVoiceIntent.NavigateHome
        "navigate_work" -> CarVoiceIntent.NavigateWork
        "stop_navigation" -> CarVoiceIntent.StopNavigation
        "music_play" -> CarVoiceIntent.MusicPlay
        "music_pause" -> CarVoiceIntent.MusicPause
        "music_next" -> CarVoiceIntent.MusicNext
        "music_previous" -> CarVoiceIntent.MusicPrevious
        "music_search" -> argument?.trim()?.takeIf { it.isNotBlank() }?.let { CarVoiceIntent.MusicSearch(it) }
        "call_contact" -> argument?.trim()?.takeIf { it.isNotBlank() }?.let { CarVoiceIntent.CallContact(it) }
        "call_number" -> argument?.trim()?.takeIf { it.isNotBlank() }?.let { CarVoiceIntent.CallNumber(it) }
        "answer_call" -> CarVoiceIntent.AnswerCall
        "hangup_call" -> CarVoiceIntent.HangupCall
        else -> null
    }
}

object CarVoiceActionExecutor {
    internal fun mapReply(result: VoiceMapResult, navigationReply: String = "") = when (result) {
        VoiceMapResult.NAVIGATION -> VoiceActionResult(true, navigationReply)
        VoiceMapResult.SEARCH -> VoiceActionResult(true, "已发送搜索请求，请在地图中确认结果。如未显示，请手动搜索")
        VoiceMapResult.SEARCH_LIMIT -> VoiceActionResult(false, "暂时无法继续调用 Yandex 搜索，请在地图中手动搜索")
        VoiceMapResult.UNSUPPORTED_FAVORITE -> VoiceActionResult(false, "当前地图不支持直接导航到家或公司，请说出具体地址")
        VoiceMapResult.EXITED_MAP -> VoiceActionResult(true, "已退出地图界面")
        VoiceMapResult.ALREADY_HOME -> VoiceActionResult(false, "当前不在全屏地图，请在地图中结束导航")
        VoiceMapResult.STOP_SENT -> VoiceActionResult(true, "已发送停止导航请求")
        VoiceMapResult.FAILED -> VoiceActionResult(false, "无法执行地图操作")
    }

    suspend fun execute(context: Context, intent: CarVoiceIntent, isCurrent: () -> Boolean): VoiceActionResult = when (intent) {
        is CarVoiceIntent.Navigate -> mapReply(MapController.navigateFromVoice(context, isCurrent, destination = intent.destination), "正在导航去${intent.destination}")
        CarVoiceIntent.NavigateHome -> mapReply(MapController.navigateFromVoice(context, isCurrent, homeOrWork = "home"), "正在为您导航回家")
        CarVoiceIntent.NavigateWork -> mapReply(MapController.navigateFromVoice(context, isCurrent, homeOrWork = "work"), "正在为您导航去公司")
        CarVoiceIntent.StopNavigation -> mapReply(MapController.navigateFromVoice(context, isCurrent, stop = true))
        CarVoiceIntent.MusicPlay -> {
            MusicBridge.play()
            VoiceActionResult(true, "已继续播放音乐")
        }
        CarVoiceIntent.MusicPause -> {
            MusicBridge.pause()
            VoiceActionResult(true, "已暂停音乐")
        }
        CarVoiceIntent.MusicNext -> {
            MusicBridge.next()
            VoiceActionResult(true, "已切换下一首")
        }
        CarVoiceIntent.MusicPrevious -> {
            MusicBridge.previous()
            VoiceActionResult(true, "已切换上一首")
        }
        is CarVoiceIntent.MusicSearch -> {
            val ok = MusicBridge.playFromSearch(intent.query)
            if (ok) VoiceActionResult(true, "正在为您播放${intent.query}")
            else VoiceActionResult(false, "当前没有活跃的音乐播放器")
        }
        CarVoiceIntent.AnswerCall -> {
            val popup = CarCallPopup.current(context)
            if (popup != null && CarCallAction.ANSWER in popup.actions) {
                popup.dispatch(context, CarCallAction.ANSWER, isCurrent)
                VoiceActionResult(true, "已接听来电")
            } else {
                VoiceActionResult(false, "当前没有可接听的来电")
            }
        }
        CarVoiceIntent.HangupCall -> {
            val popup = CarCallPopup.current(context)
            if (popup != null && CarCallAction.END in popup.actions) {
                popup.dispatch(context, CarCallAction.END, isCurrent)
                VoiceActionResult(true, "已挂断通话")
            } else {
                VoiceActionResult(false, "当前没有进行中的通话")
            }
        }
        is CarVoiceIntent.CallNumber -> placeCall(context, intent.number, intent.number, isCurrent)
        is CarVoiceIntent.CallContact -> {
            val resolved = findContactPhoneNumber(context, intent.name)
            when {
                resolved == ContactLookupResult.NoPermission ->
                    VoiceActionResult(false, "需要通讯录权限才能按姓名拨号")
                resolved is ContactLookupResult.Found ->
                    placeCall(context, resolved.number, resolved.displayName, isCurrent)
                else ->
                    VoiceActionResult(false, "通讯录中未找到${intent.name}")
            }
        }
        is CarVoiceIntent.Unknown -> VoiceActionResult(false, "")
    }

    private sealed interface ContactLookupResult {
        data class Found(val displayName: String, val number: String) : ContactLookupResult
        data object NotFound : ContactLookupResult
        data object NoPermission : ContactLookupResult
    }

    private fun findContactPhoneNumber(context: Context, nameQuery: String): ContactLookupResult {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return ContactLookupResult.NoPermission
        }
        val projection = arrayOf(
            ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
            ContactsContract.CommonDataKinds.Phone.NUMBER,
        )
        val selection = "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} LIKE ?"
        val args = arrayOf("%$nameQuery%")
        return runCatching {
            context.contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                projection,
                selection,
                args,
                null,
            )?.use { cursor ->
                var bestName: String? = null
                var bestNumber: String? = null
                while (cursor.moveToNext()) {
                    val displayName = cursor.getString(0)?.trim().orEmpty()
                    val number = cursor.getString(1)?.trim().orEmpty()
                    if (number.isBlank()) continue
                    if (displayName.equals(nameQuery, ignoreCase = true)) {
                        return@use ContactLookupResult.Found(displayName, number)
                    }
                    if (bestNumber == null) {
                        bestName = displayName
                        bestNumber = number
                    }
                }
                if (bestNumber != null) ContactLookupResult.Found(bestName ?: nameQuery, bestNumber)
                else ContactLookupResult.NotFound
            } ?: ContactLookupResult.NotFound
        }.getOrDefault(ContactLookupResult.NotFound)
    }

    private fun placeCall(context: Context, rawNumber: String, label: String, isCurrent: () -> Boolean): VoiceActionResult {
        val number = rawNumber.filter { it.isDigit() || it == '+' }
        if (number.isBlank()) return VoiceActionResult(false, "电话号码无效")
        val canDirectCall = ContextCompat.checkSelfPermission(context, Manifest.permission.CALL_PHONE) ==
            PackageManager.PERMISSION_GRANTED
        val action = if (canDirectCall) Intent.ACTION_CALL else Intent.ACTION_DIAL
        val intent = Intent(action, Uri.parse("tel:$number")).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        // Contact lookup and permission checks can outlive a cancelled turn.
        if (!isCurrent()) return VoiceActionResult(false, "")
        val ok = runCatching {
            context.applicationContext.startActivity(intent)
            true
        }.getOrDefault(false)
        return if (ok) {
            if (canDirectCall) VoiceActionResult(true, "正在呼叫$label")
            else VoiceActionResult(true, "已为您打开拨号界面")
        } else {
            VoiceActionResult(false, "无法发起拨号")
        }
    }
}
