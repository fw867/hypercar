package io.github.hypercar.spike

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import android.hardware.HardwareBuffer
import android.os.Build
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.SharedMemory
import android.os.SystemClock
import android.os.UserHandle
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import android.view.SurfaceControl
import io.github.hypercar.carui.MapProvider
import io.github.hypercar.core.CarWithMapIdentity
import io.github.hypercar.session.StartupRequirements
import io.github.hypercar.carui.dedicatedMapWindow
import io.github.hypercar.carui.instrumentMapWindow
import io.github.hypercar.carui.readInstrumentMap
import io.github.hypercar.carui.visibleInstrumentMapWindow
import java.io.ByteArrayOutputStream

private const val WINDOW_DUMP_TIMEOUT_SECONDS = 2L

// Some timeout implementations propagate SIGTERM as 128 + 15. A cancellation
// or early termination of dumpsys itself does not prove that the wrapper expired.
internal fun windowDumpTimedOut(code: Int, wrappedMs: Long?, lines: List<String>): Boolean =
    code == 124 || (code == 143 && wrappedMs != null && wrappedMs >= WINDOW_DUMP_TIMEOUT_SECONDS * 1000) ||
        lines.any { "DUMP TIMEOUT" in it }

/** No composed-display readback: SurfaceFlinger filters by UID during composition. */
internal object ShellInstrumentMap {
    fun capture(
        context: Context, id: Int, width: Int, height: Int, areaWidth: Int, areaHeight: Int,
        fillBackground: Boolean, cropLeft: Int, cropTop: Int, pixels: SharedMemory, source: CarWithMapIdentity? = null,
        provider: MapProvider? = MapProvider.AMAP, bound: () -> Boolean,
    ): IntArray? {
        if (id <= 0 || source != null && (source.id != id || source.type != 5)) return null
        val plan = InstrumentMapCapture.plan(width, height, areaWidth, areaHeight, fillBackground,
            topForHeight = { cropTop }, leftForWidth = { cropLeft }) ?: return null
        // A zero-length reply explicitly retires the requested CarLife+ window. A null
        // reply is just a missed frame (e.g. no pixels yet) and keeps the binding.
        val trackedWindow = source?.windowToken != null || source?.amapWindowToken != null
        if (!bound()) return if (trackedWindow) intArrayOf() else null
        if (pixels.size != plan.byteCount) return null
        if (provider?.supportsInstrumentMap == false || source != null && provider != source.mapProvider) return null
        val pkg = source?.layerPackage ?: provider?.packageName ?: return null
        val pm = context.packageManager
        val uid = pm.getApplicationInfo(pkg, 0).uid
        // Shared UIDs cannot distinguish other packages' layers.
        if (uid < android.os.Process.FIRST_APPLICATION_UID || pm.getPackagesForUid(uid)?.singleOrNull() != pkg) return null
        val user = UserHandle::class.java.getMethod("getUserId", Int::class.javaPrimitiveType).invoke(null, uid) as Int
        // Only the native crop uses the fast path. The existing full-source
        // fallback starts a separate, fully checked capture via dumpsys, so a
        // ROM with persistently oversized Binder dumps can still supply pixels.
        val direct = fillBackground && source?.fastAmapCapture == true
        var lostWindow = false
        val result = readInstrumentMap(uid, user,
            window = {
                mapWindow(context, id, source, provider, uid, direct) { lostWindow = true }?.takeIf {
                    bound().also { current -> if (trackedWindow && !current) lostWindow = true }
                }
            },
            captureUid = { ownerUid -> captureLayers(id, plan, ownerUid, earlyMirrorRetry(source)) },
            publish = publish@{ image ->
                if (image.rowBytes != image.width * 4) return@publish null
                val buffer = pixels.mapReadWrite()
                try {
                    image.copyPixelsToBuffer(buffer)
                    buffer.flip()
                    if (!plan.hasMapPixels(buffer.asIntBuffer(), image.width, image.height)) return@publish null
                } finally { SharedMemory.unmap(buffer) }
                intArrayOf(image.width, image.height)
            }, release = Bitmap::recycle)
        return if (lostWindow) intArrayOf() else result
    }

    private fun mapWindow(context: Context, id: Int, source: CarWithMapIdentity?, provider: MapProvider?, uid: Int,
        direct: Boolean, onWindowLost: () -> Unit): io.github.hypercar.carui.InstrumentMapWindow? {
        if (source != null && source.id != id) return null
        if (source?.contentWindow == true && !source.systemMapWindow)
            return ShellCarWithMap.currentContentWindow(context, source, onWindowLost = onWindowLost)
        if (provider == null) return null
        if (source?.xiaomiAmap == true) {
            val token = source.amapWindowToken ?: return null
            if (!ShellCarWithMap.currentXiaomiAmap(source, false, onWindowLost)) return null
            return io.github.hypercar.carui.InstrumentMapWindow(token, uid / 100_000)
        }
        if (source?.boundCarPlusMap == true)
            return ShellCarWithMap.captureCarPlusWindow(context, source, direct, onWindowLost)
        // System CarLife+ needs two full sections, each with its own capture budget.
        val displays = (if (source?.systemMapWindow == true) ShellCarWithMap.systemWindowDump("displays")
            else windowDump("displays", direct)) ?: return null
        if (source == null) return dedicatedMapWindow(displays, id, provider, uid) { windowDump("windows") }
        return if (source.windowToken != null || source.ownerPackage in StartupRequirements.SYSTEM_MAP_PACKAGES) {
            ShellCarWithMap.currentSystemWindow(context, source, displays, direct, onWindowLost)
        } else instrumentMapWindow(displays.asSequence(), id, provider) {
            windowDump("windows", direct)?.let { visibleInstrumentMapWindow(it, id) }
        }
    }

    internal fun windowDump(section: String, direct: Boolean = false): List<String>? =
        queryWindow(direct, { binderWindowDump(section) }, { shellWindowDump(section) })

    // A timeout or an oversized dump invalidates this observation. Never fill in
    // missing lines from another snapshot, or wait for a shell retry on timeout.
    internal inline fun queryWindow(direct: Boolean, binder: () -> List<String>?,
                                    shell: () -> List<String>?): List<String>? {
        if (direct) {
            try {
                return binder()
            } catch (_: Exception) {
                // Keep the existing shell path on systems without direct service dumps.
            }
        }
        return shell()
    }

    internal fun shellWindowDump(section: String, cancellation: WindowDumpCancellation? = null,
                                 onTimeout: (() -> Unit)? = null): List<String>? {
        val command = listOf("/system/bin/dumpsys", "-t", "1", "window", section)
        // A bounded worker must own the actual pipe writer, not the timeout wrapper.
        val started = if (cancellation == null && onTimeout != null) SystemClock.elapsedRealtime() else null
        val process = ProcessBuilder(if (cancellation == null)
            listOf("/system/bin/timeout", WINDOW_DUMP_TIMEOUT_SECONDS.toString()) + command else command)
            .redirectErrorStream(true).start()
        return try {
            cancellation?.register { process.destroyForcibly() }
            val lines = process.inputStream.bufferedReader().use { it.readLines() }
            val code = process.waitFor()
            if (code != 0 && onTimeout != null &&
                windowDumpTimedOut(code, started?.let { SystemClock.elapsedRealtime() - it }, lines)) onTimeout()
            lines.takeIf { code == 0 }
        } finally {
            cancellation?.release()
            process.destroy()
        }
    }

    private fun windowService() = Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java)
        .invoke(null, "window") as IBinder

    // Keep independent pre/post capture snapshots without forking dumpsys per check.
    internal fun binderWindowDump(section: String, deadline: Long = SystemClock.elapsedRealtime() + 120L,
                                  onTimeout: (() -> Unit)? = null): List<String>? {
        val service = windowService()
        val (reader, writer) = ParcelFileDescriptor.createPipe()
        reader.use {
            writer.use {
                if (SystemClock.elapsedRealtime() >= deadline) {
                    onTimeout?.invoke()
                    return null
                }
                service.dumpAsync(it.fileDescriptor, arrayOf(section))
            }
            val pipe = arrayOf(StructPollfd().apply {
                fd = reader.fileDescriptor
                events = OsConstants.POLLIN.toShort()
            })
            // A typical Xiaomi visible-apps dump is ~75 KiB. Avoid growing
            // and copying a 64 KiB buffer for every capture and write check.
            val data = ByteArrayOutputStream(96 * 1024)
            val buffer = ByteArray(16 * 1024)
            while (true) {
                val left = (deadline - SystemClock.elapsedRealtime()).toInt()
                if (left <= 0 || Os.poll(pipe, left) == 0) {
                    onTimeout?.invoke()
                    return null
                }
                val count = Os.read(reader.fileDescriptor, buffer, 0, buffer.size)
                if (count == 0) break
                if (data.size() + count > 2 * 1024 * 1024) return null
                data.write(buffer, 0, count)
            }
            return data.toString("UTF-8").lines()
        }
    }

    internal fun earlyMirrorRetry(source: CarWithMapIdentity?) =
        source?.contentWindow == true || source?.boundCarPlusAmap == true

    private fun captureLayers(id: Int, plan: InstrumentMapCapture, uid: Int, earlyRetry: Boolean): Bitmap? {
        val binder = windowService()
        val windowApi = Class.forName("android.view.IWindowManager")
        val wm = Class.forName("android.view.IWindowManager\$Stub").getMethod("asInterface", IBinder::class.java)
            .invoke(null, binder)
        val surfaceType = SurfaceControl::class.java
        val mirror = surfaceType.getConstructor().newInstance()
        try {
            val created = windowApi.getMethod("mirrorDisplay", Int::class.javaPrimitiveType, surfaceType)
                .invoke(wm, id, mirror)
            if (created != true || !mirror.isValid) return null
            val argsType = if (Build.VERSION.SDK_INT < 34) Class.forName("android.view.SurfaceControl\$LayerCaptureArgs")
                else try { Class.forName("android.window.ScreenCaptureInternal\$LayerCaptureArgs") }
                catch (_: ClassNotFoundException) { Class.forName("android.window.ScreenCapture\$LayerCaptureArgs") }
            val api = argsType.declaringClass ?: return null
            val builderType = Class.forName(argsType.name + "\$Builder")
            val builder = builderType.getConstructor(surfaceType).newInstance(mirror)
            val crop = Rect(plan.left, plan.top, plan.left + plan.width, plan.top + plan.height)
            builderType.getMethod("setSourceCrop", Rect::class.java).invoke(builder, crop)
            builderType.getMethod("setFrameScale", Float::class.javaPrimitiveType).invoke(builder, plan.scale)
            val args = filteredArgs(builder, uid)
            val capture = api.getMethod("captureLayers", argsType)
            val shot = if (earlyRetry) captureContentMirror { capture.invoke(null, args) }
                else captureLatchedMirror { capture.invoke(null, args) }
            if (shot == null) return null
            val shotType = shot.javaClass
            val buffer = shotType.getMethod("getHardwareBuffer").invoke(shot) as? HardwareBuffer ?: return null
            buffer.use {
                if (!plan.accepts(buffer.width, buffer.height) ||
                    shotType.getMethod("containsSecureLayers").invoke(shot) != false) return null
                val image = shotType.getMethod("asBitmap").invoke(shot) as? Bitmap ?: return null
                try { return image.copy(Bitmap.Config.ARGB_8888, false) } finally { image.recycle() }
            }
        } finally { mirror.release() }
    }

    // WMS returns the mirror before SurfaceFlinger commits its layers. Keep the same
    // mirror and UID-filtered arguments. A non-null shot still undergoes all checks.
    internal inline fun <T> captureLatchedMirror(waitForCommit: () -> Unit = { Thread.sleep(40) }, capture: () -> T?): T? {
        capture()?.let { return it }
        waitForCommit()
        return capture()
    }

    // A projected app mirror can commit within one refresh. Try it early while
    // retaining the same 40 ms wait budget and the original UID-filtered mirror.
    internal inline fun <T> captureContentMirror(waitMs: (Long) -> Unit = { Thread.sleep(it) }, capture: () -> T?): T? {
        capture()?.let { return it }
        waitMs(12)
        capture()?.let { return it }
        waitMs(28)
        return capture()
    }

    internal fun filteredArgs(builder: Any, uid: Int, policyValues: () -> Class<*> = {
        Class.forName("android.window.ScreenCapture\$ScreenCaptureParams")
    }): Any {
        require(uid >= android.os.Process.FIRST_APPLICATION_UID)
        val type = builder.javaClass
        type.getMethod("setUid", Long::class.javaPrimitiveType).invoke(builder, uid.toLong())
        val legacy = try { type.getMethod("setCaptureSecureLayers", Boolean::class.javaPrimitiveType) }
            catch (_: NoSuchMethodException) { null }
        if (legacy != null) legacy.invoke(builder, false)
        else {
            val policy = policyValues()
            type.getMethod("setSecureContentPolicy", Int::class.javaPrimitiveType).invoke(builder,
                policy.getField("SECURE_CONTENT_POLICY_REDACT").getInt(null))
            type.getMethod("setProtectedContentPolicy", Int::class.javaPrimitiveType).invoke(builder,
                policy.getField("PROTECTED_CONTENT_POLICY_REDACT").getInt(null))
        }
        return type.getMethod("build").invoke(builder)
    }
}
