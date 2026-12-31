package io.github.hypercar.spike

import android.os.SharedMemory

internal typealias CarPlusFrameMemory = CarPlusFrameSlot<SharedMemory>

/**
 * One scratch buffer per bound Car+ window. Only the allocation is reusable.
 * Each synchronous capture must write and validate a complete new frame.
 * A retired or failed Binder call can never donate its buffer to another request.
 */
internal class CarPlusFrameSlot<T : AutoCloseable>(private val create: (Int) -> T) : AutoCloseable {
    private var idle: T? = null
    private var capacity = 0
    private var closed = false
    private var busy = false

    fun <R : Any> capture(bytes: Int, read: (T) -> R?): R? {
        val spare = synchronized(this) {
            if (closed || busy) return null
            busy = true
            idle.also { idle = null }
        }
        var active: T? = null
        var complete = false
        try {
            val memory = if (spare != null && capacity == bytes) spare else {
                spare?.close()
                create(bytes)
            }
            active = memory
            val result = read(memory) ?: return null
            complete = true
            return result
        } finally {
            val keep = synchronized(this) {
                busy = false
                if (!closed && complete && bytes <= 8 * 1024 * 1024) {
                    capacity = bytes
                    idle = active
                    true
                } else false
            }
            if (!keep) active?.close()
        }
    }

    override fun close() {
        synchronized(this) {
            closed = true
            idle.also { idle = null }
        }?.close()
    }
}
