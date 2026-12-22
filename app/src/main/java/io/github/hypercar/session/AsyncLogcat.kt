package io.github.hypercar.session

import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/** Also used in Shizuku's separate process. Never forward Logcat-only messages to a user export. */
internal object AsyncLogcat {
    private val queue = AsyncLogQueue(onFailure = ::writerFailure) { batch ->
        batch.forEach(::write)
    }

    init {
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch { queue.run() }
    }

    fun i(tag: String, message: String, error: Throwable? = null) {
        queue.enqueue(message, tag = tag, throwable = error)
    }

    fun w(tag: String, message: String, error: Throwable? = null) {
        queue.enqueue(message, AsyncLogQueue.Source.ERROR, tag = tag, throwable = error, warning = true)
    }

    fun e(tag: String, message: String, error: Throwable? = null) {
        queue.enqueue(message, AsyncLogQueue.Source.CRITICAL, tag = tag, throwable = error)
    }

    // Called only on the two background consumers. Never enqueue a failure into its own queue.
    fun write(line: AsyncLogQueue.Line) {
        val tag = line.tag ?: "HyperCar"
        try {
            if (line.throwable == null) {
                val priority = when {
                    line.warning -> Log.WARN
                    line.important -> Log.ERROR
                    else -> Log.INFO
                }
                Log.println(priority, tag, line.text)
                return
            }
            when {
                line.warning -> Log.w(tag, line.text, line.throwable)
                line.important -> Log.e(tag, line.text, line.throwable)
                else -> Log.i(tag, line.text, line.throwable)
            }
        } catch (_: RuntimeException) {
            // Logcat being unavailable must not interrupt file logging.
        }
    }

    fun writerFailure(error: Exception) {
        runCatching { Log.e("HyperCar", "Background log write failed", error) }
    }
}
