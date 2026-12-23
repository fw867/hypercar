package io.github.hypercar.iap2

/** A cancellable RFCOMM connect deadline shared by the timer and the dialing thread. */
internal class PendingDialTimeout {
    private var expired = false
    private var completed = false
    private var close: (() -> Unit)? = null

    fun attach(close: () -> Unit): Boolean {
        val expiredNow = synchronized(this) {
            if (expired) true else {
                this.close = close
                false
            }
        }
        if (expiredNow) {
            close()
            return false
        }
        return true
    }

    @Synchronized fun complete(): Boolean {
        if (expired) return false
        completed = true
        close = null
        return true
    }

    fun expire(): Boolean {
        val action = synchronized(this) {
            if (completed || expired) return false
            expired = true
            val pending = close
            close = null
            pending
        }
        action?.invoke()
        return true
    }
}
