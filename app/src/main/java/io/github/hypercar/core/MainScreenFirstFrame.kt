package io.github.hypercar.core

import android.os.SystemClock
import io.github.hypercar.session.HyperCarRepo
import java.util.concurrent.atomic.AtomicLong

/** A diagnostic ID travels on a keyframe only. It has no effect on source admission. */
internal class MainScreenFirstFrame private constructor(
    val attempt: Long, val engineToken: Long, val projection: Long, val source: String,
) {
    val id = nextId.incrementAndGet()
    fun fullscreen() = MainScreenFirstFrame(attempt, engineToken, projection, "fullscreen")
    fun returnToHome() = MainScreenFirstFrame(attempt, engineToken, projection, "home_return")

    fun log(stage: String, detail: String, uptimeMs: Long = SystemClock.uptimeMillis()) {
        HyperCarRepo.log("MAIN-FIRST-FRAME: trace=$id attempt=$attempt engineToken=$engineToken " +
            "projection=$projection source=$source stage=$stage uptimeMs=$uptimeMs $detail")
    }

    companion object {
        private val nextId = AtomicLong()

        fun home(attempt: Long, projection: Long, reuse: Boolean): MainScreenFirstFrame? {
            if (attempt <= 0) return null
            val engineToken = RustCoreBridge.nativeVoiceKeyToken()
            if (engineToken == 0L) return null
            return MainScreenFirstFrame(attempt, engineToken, projection, if (reuse) "home_reused" else "home")
        }
    }
}
