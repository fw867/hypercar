package io.github.hypercar.spike

internal fun <T> dispatchWechatButton(pair: Pair<T, T>, answer: Boolean, current: () -> Boolean,
    resolve: () -> Pair<T, T>?, click: (T) -> Boolean): Boolean =
    current() && resolve() == pair && current() && click(if (answer) pair.first else pair.second)

/** Evidence belongs to one visible WeChat window and one notification, never joined across calls. */
internal class WechatButtons<T>(private val caller: String) {
    private var named = false
    private var voice = false
    private var video = false
    private val answer = mutableListOf<T>()
    private val decline = mutableListOf<T>()

    fun label(text: String) {
        val line = text.trim()
        if (line == caller || (line.startsWith(caller) && voiceInvite.matches(line.removePrefix(caller).trim()))) named = true
        if (text.contains("语音通话") || text.contains("语音聊天") || text.contains("voice call", true)) voice = true
        if (text.contains("视频") || text.contains("video", true)) video = true
    }

    fun button(pkg: String, text: String, target: T) {
        if (pkg != PACKAGE) return
        when (text.trim().lowercase()) {
            "接听", "接聽", "answer", "accept" -> answer.add(target)
            "拒绝", "拒絕", "拒接", "decline", "reject" -> decline.add(target)
        }
    }

    fun pair(): Pair<T, T>? {
        if (caller.isBlank() || !named || !voice || video) return null
        val accept = answer.singleOrNull() ?: return null
        val reject = decline.singleOrNull() ?: return null
        return if (accept != reject) accept to reject else null
    }

    companion object {
        const val PACKAGE = "com.tencent.mm"
        private val voiceInvite = Regex("""(?:邀请你(?:进行)?语音(?:通话|聊天)|invites you to a voice call)[.…。]*""",
            RegexOption.IGNORE_CASE)
    }
}
