package io.github.hypercar.spike

import android.os.Binder
import android.os.IBinder
import android.view.Display

/** Display window policies that require the shell UserService identity. */
internal object ShellDisplayWindow {
    private const val LOCAL = 0
    private const val MOVE_TO_PRIMARY = 1
    private const val DESTROY_ON_REMOVAL = 2
    private const val FLAG_TRUSTED = 1 shl 7  // Display.FLAG_TRUSTED, distinct from the creation flag.

    fun resizeTarget(name: String, previous: Triple<Int, Int, Int>?, width: Int, height: Int,
                     requestedDpi: Int): Triple<Int, Int, Int>? {
        if (width <= 0 || height <= 0 || requestedDpi <= 0) return null
        // A retained AMap task restarts on a density change. Even if the app lost
        // its snapshot, the display owner still knows the density used at creation.
        val dpi = if (name == "hypercar-map-amap") previous?.third?.takeIf { it > 0 } ?: requestedDpi
            else requestedDpi
        return Triple(width, height, dpi).takeUnless { it == previous }
    }

    fun configureIme(display: Display, flags: Int?, checkFirst: Boolean = false): String {
        if (flags == null) return "unavailable(display flags)"
        if (flags and FLAG_TRUSTED == 0) return "unavailable(untrusted display)"
        return imePolicy(display.displayId, setLocal = true, checkFirst = checkFirst)
    }

    fun readIme(displayId: Int): String = imePolicy(displayId, setLocal = false)

    fun movesContentToPrimary(displayId: Int): Boolean = displayId > 0 && windowManager { api, wm ->
        val read = api.getMethod("getRemoveContentMode", Int::class.javaPrimitiveType)
        (read.invoke(wm, displayId) == MOVE_TO_PRIMARY).toString()
    } == "true"

    fun destroyContentOnRemoval(displayId: Int): String = windowManager { api, wm ->
        val read = api.getMethod("getRemoveContentMode", Int::class.javaPrimitiveType)
        val original = read.invoke(wm, displayId) as Int
        if (original == DESTROY_ON_REMOVAL) return@windowManager "destroy"
        val write = api.getMethod("setRemoveContentMode", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
        write.invoke(wm, displayId, DESTROY_ON_REMOVAL)
        var confirmed = false
        try {
            val actual = read.invoke(wm, displayId) as Int
            confirmed = actual == DESTROY_ON_REMOVAL
            if (confirmed) "destroy" else "unavailable(mode=$actual)"
        } finally {
            if (!confirmed) runCatching { write.invoke(wm, displayId, original) }
        }
    }

    private fun imePolicy(displayId: Int, setLocal: Boolean, checkFirst: Boolean = false): String = windowManager { api, wm ->
        val read = api.getMethod("getDisplayImePolicy", Int::class.javaPrimitiveType)
        val previous = if (checkFirst) read.invoke(wm, displayId) as Int else null
        if (previous == LOCAL) return@windowManager "local"
        if (setLocal) {
            api.getMethod("setDisplayImePolicy", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
                .invoke(wm, displayId, LOCAL)
        }
        val actual = read.invoke(wm, displayId) as Int
        when {
            actual == LOCAL && previous != null -> "local(restored_from=$previous)"
            actual == LOCAL -> "local"
            setLocal -> "unavailable(policy=$actual)"
            actual == 1 -> "fallback_display"
            actual == 2 -> "hide"
            else -> "unknown($actual)"
        }
    }

    private fun windowManager(action: (Class<*>, Any) -> String): String {
        val identity = Binder.clearCallingIdentity()
        return try {
            val binder = Class.forName("android.os.ServiceManager")
                .getMethod("getService", String::class.java).invoke(null, "window") as IBinder
            val api = Class.forName("android.view.IWindowManager")
            val wm = Class.forName("android.view.IWindowManager\$Stub")
                .getMethod("asInterface", IBinder::class.java).invoke(null, binder)
            action(api, requireNotNull(wm))
        } catch (t: Throwable) {
            val cause = (t as? java.lang.reflect.InvocationTargetException)?.targetException ?: t
            // Keep the display usable on ROMs which deny this operation, but expose the failure.
            "unavailable(${cause.javaClass.simpleName}: ${cause.message})"
        } finally {
            Binder.restoreCallingIdentity(identity)
        }
    }
}
