package io.github.hypercar.navigation

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Binder
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import android.os.ParcelFileDescriptor
import io.github.hypercar.session.HyperCarRepo
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

/** App-owned binding: Android needs a registered application thread, which shell lacks. */
internal object AmapLinkProbe {
    private const val CONTROL = "com.amap.linksdk.aidldefine.ILinkSdkControl"
    private const val CALLBACK = "com.amap.linksdk.aidldefine.ILinkSdkCallback"
    private val main = Handler(Looper.getMainLooper())
    private var active: Reader? = null
    @Synchronized fun start(context: Context, mapStarted: Boolean = false) {
        if (!HyperCarRepo.mapNavigationAllowed && !HyperCarRepo.carLifeLinkTripAllowed) return
        if (active?.diagnosticOnly == true) { active?.close(); active = null }
        val reader = active ?: Reader(context.applicationContext, diagnosticOnly = false).also { active = it }
        reader.bind(mapStarted) // A real map launch renews an exhausted startup retry budget.
    }
    @Synchronized fun stop() { active?.close(); active = null }
    @Synchronized fun onSystemGuidance(claim: () -> Boolean) {
        active?.takeUnless { it.diagnosticOnly }?.offerGuidance(claim)
    }
    /** DUMP-protected diagnostics exercise exactly the production binding implementation. */
    @Synchronized fun startForDebug(context: Context) {
        if (active != null) { HyperCarRepo.log("HUD-DEBUG: 已在运行"); return }
        active = Reader(context.applicationContext, diagnosticOnly = true).also { it.bind() }
    }
    @Synchronized fun stopForDebug() {
        // A navigation session may have replaced the temporary diagnostic reader.
        if (active?.diagnosticOnly == true) stop()
    }

    private class Reader(private val context: Context, val diagnosticOnly: Boolean) {
        private val worker = Executors.newSingleThreadExecutor { Thread(it, "amap-hud-link").apply { isDaemon = true } }
        @Volatile private var closed = false
        private val state = LinkBindingState()
        private var current: Attempt? = null // main thread
        private val pendingFds = java.util.concurrent.ConcurrentHashMap.newKeySet<ParcelFileDescriptor>()
        private val retry = Runnable { bindOnMain(false, false) }
        private var startupRetryAt = 0L
        private var count = 0
        private var fdCount = 0
        private var nextGuidanceLogAt = 0L
        private val mapDiagnosticValues = mutableMapOf<Int, String>()
        private var mapDiagnosticLines = 0
        private val sourceUid = runCatching { context.packageManager.getApplicationInfo("com.autonavi.minimap", 0).uid }.getOrDefault(-1)
        private fun log(message: String) = HyperCarRepo.log("HUD-LINK: $message")
        private fun queue(task: () -> Unit) {
            if (closed) return
            try { worker.execute { if (!closed) runCatching(task).onFailure { log("error=${it.javaClass.simpleName}") } } }
            catch (_: RejectedExecutionException) { }
        }
        fun bind(mapStarted: Boolean = false) {
            main.post { bindOnMain(mapStarted, false) }
        }
        fun offerGuidance(claim: () -> Boolean) {
            if (sourceUid >= 0 && state.offerGuidance(claim)) main.post { bindOnMain(false, true) }
        }
        private fun bindOnMain(mapStarted: Boolean, guidance: Boolean) {
            if (closed || current != null) return
            if (mapStarted) state.mapStarted()
            val token = if (guidance) {
                state.beginForGuidance() ?: return
            } else state.begin() ?: run {
                log("startup retries exhausted; check map startup/关联启动 permission")
                return
            }
            if (!guidance) startupRetryAt = 0L
            main.removeCallbacks(retry)
            // Older builds wrote a raw route sample. Do not create a replacement,
            // even for a diagnostic binding. No relative path if storage is unavailable.
            if (count == 0) queue {
                context.getExternalFilesDir("diagnostics")?.let { dir ->
                    java.io.File(dir, "hud-link-capture.json").delete()
                }
            }
            if (sourceUid < 0) { log("map not installed"); return }
            val attempt = Attempt(token)
            current = attempt
            val intent = Intent("com.autonavi.minimap.service.NAVIGATION_SERVICE").setComponent(
                ComponentName("com.autonavi.minimap", "com.amap.bundle.wearable.connect.glass.AmapLinkService"))
            attempt.bound = runCatching { context.bindService(intent, attempt.connection, Context.BIND_AUTO_CREATE) }
                .onFailure { log("bind error=${it.javaClass.simpleName}") }.getOrDefault(false)
            log("bind=${attempt.bound} attempt=${state.attempts} ownUid=${android.os.Process.myUid()} " +
                "trigger=${if (guidance) "system_guidance" else "startup"}")
            if (attempt.bound) main.postDelayed(attempt.watchdog, 10_000)
            else retry(attempt, "not accepted; waiting for map/关联启动 permission")
        }
        private fun retry(attempt: Attempt, reason: String) {
            if (closed || current !== attempt) return
            attempt.retire(); current = null
            // An extra guidance attempt must not push back an existing startup timer.
            val now = android.os.SystemClock.uptimeMillis()
            if (startupRetryAt == 0L) startupRetryAt = now + state.retryDelayMillis
            log("$reason; rebind in ${(startupRetryAt - now).coerceAtLeast(0L)}ms")
            main.removeCallbacks(retry)
            main.postAtTime(retry, startupRetryAt)
            bindOnMain(false, true)
        }
        private inner class Attempt(private val token: Long) {
            private val payload = LinkPayload(
                carPlus = { HyperCarRepo.carPlusLinkTripAllowed },
                projected = { HyperCarRepo.carPlusLinkTripAllowed || HyperCarRepo.xiaomiInstrumentMapSelected },
            )
            private var callbackOrder = 0L
            private val navigationToken = if (diagnosticOnly) 0L else AmapLinkNavigation.begin()
            @Volatile private var retired = false
            @Volatile private var authenticated = false
            @Volatile private var registered = false
            @Volatile private var remote: IBinder? = null
            var bound = false // main thread
            private fun alive() = !closed && !retired && state.accepts(token)
            val watchdog = Runnable { if (alive() && !registered) retry(this, "bind/auth timeout") }
            val connection = object : ServiceConnection {
                override fun onServiceConnected(name: ComponentName, service: IBinder) {
                    if (!alive()) return
                    remote = service
                    queue { register(service) }
                }
                override fun onServiceDisconnected(name: ComponentName) { remote = null; retry(this@Attempt, "service disconnected") }
                override fun onBindingDied(name: ComponentName) { remote = null; retry(this@Attempt, "binding died") }
                override fun onNullBinding(name: ComponentName) { retry(this@Attempt, "null binding") }
            }
            private fun acceptPayload(text: String, receivedAt: Long, order: Long) {
                payload.trackDiscardedTurns({ drops ->
                    if (alive() && HyperCarRepo.carPlusLinkTripAllowed)
                        log("Car+ queued_turns_discarded=$drops reason=fragment_or_selection")
                }) { processPayload(text, receivedAt, order) }
            }
            private fun processPayload(text: String, receivedAt: Long, order: Long) {
                val message = payload.accept(text, receivedAt, order) ?: return
                var decoded = false
                try {
                    decoded = receive(message, navigationToken, receivedAt, payload)
                } finally {
                    if (!decoded) payload.discardFrom(message.order, receivedAt)
                }
                if (message.completedOrder == message.order || !alive() || !registered) return
                payload.drainReady { stamp, type, data ->
                    AmapLinkNavigation.accept(navigationToken, type, data,
                        android.os.SystemClock.elapsedRealtime(), stamp.receivedAt, stamp, payload)
                }
            }
            private val callback = object : Binder() {
                // Assign the sequence and enqueue in one step across Binder threads.
                // Pipe reads and all decoding still run on the single reader worker.
                @Synchronized override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                    if (code == INTERFACE_TRANSACTION) { reply?.writeString(CALLBACK); return true }
                    if (code !in 1..2 || Binder.getCallingUid() != sourceUid) return false
                    data.enforceInterface(CALLBACK)
                    // Stamp before queueing or reading an FD. Several callbacks
                    // can share one elapsedRealtime millisecond.
                    val order = ++callbackOrder
                    val receivedAt = android.os.SystemClock.elapsedRealtime()
                    if (code == 1) {
                        val text = data.readString()
                        // A synchronous initial callback can arrive before registerListener returns.
                        if (alive() && authenticated && text != null && text.length <= 131072)
                            queue { if (alive() && registered) acceptPayload(text, receivedAt, order) }
                    } else {
                        // Actual SDK AIDL is (String metadata, ParcelFileDescriptor fd).
                        val metadata = data.readString()
                        val fd = if (data.readInt() != 0) ParcelFileDescriptor.CREATOR.createFromParcel(data) else null
                        if (fd != null) {
                            if (!alive() || !authenticated) fd.close()
                            else {
                                pendingFds.add(fd)
                                try { worker.execute {
                                    try {
                                        ParcelFileDescriptor.AutoCloseInputStream(fd).use { input ->
                                            val descriptor = JSONObject(metadata ?: "{}")
                                            val length = descriptor.optLong("dataLength", -1)
                                            check(length in 1..LinkPayload.MAX_BYTES.toLong())
                                            val text = LinkPayload.read(input)
                                            check(text.length.toLong() == length)
                                            if (alive() && registered) {
                                                fdCount++
                                                if (fdCount <= 4 || fdCount and (fdCount - 1) == 0) log("FD payload chars=${text.length} count=$fdCount; content not logged")
                                                acceptPayload(text, receivedAt, order)
                                            }
                                        }
                                    } catch (error: Exception) { if (alive()) log("FD payload error=${error.javaClass.simpleName}") }
                                    finally { pendingFds.remove(fd); runCatching { fd.close() } }
                                } } catch (_: RejectedExecutionException) { pendingFds.remove(fd); fd.close() }
                            }
                        }
                    }
                    reply?.writeNoException()
                    return true
                }
            }
            private fun register(service: IBinder) {
                if (!alive()) return
                try {
                    check(service.interfaceDescriptor == CONTROL)
                    val authResult = call(service, 1).let { response -> try {
                        JSONObject(response.readString().orEmpty())
                    } finally { response.recycle() } }
                    val auth = authResult.optString("status") == "success"
                    log("authenticate=${if (auth) "success" else "not-success"}; token not logged")
                    if (!alive()) return
                    if (!auth) { main.post { retry(this, "authentication not accepted") }; return }
                    authenticated = true
                    val accepted = call(service, 3) { it.writeStrongBinder(callback) }.let { response -> try {
                        response.readInt() != 0
                    } finally { response.recycle() } }
                    if (!alive()) {
                        if (accepted) runCatching { call(service, 4) { it.writeStrongBinder(callback) }.recycle() }
                        return
                    }
                    registered = accepted
                    log("registered=$accepted; awaiting actual guidance, registration is not HUD output")
                    main.post {
                        if (!alive()) return@post
                        if (accepted) { state.registered(token); startupRetryAt = 0L; main.removeCallbacks(watchdog) }
                        else retry(this, "registration not accepted")
                    }
                    // Documented read-only commands: refresh key guidance and query structure.
                    val authToken = authResult.optJSONObject("data")?.optString("token").orEmpty()
                    if (accepted && authToken.isNotEmpty()) for (cmd in listOf(7, 5)) {
                        if (!alive()) break
                        val request = JSONObject().put("cmd", cmd).put("requestId", (System.nanoTime() % 900000 + 100000).toInt())
                            .put("token", authToken).put("sessionId", "hypercar-$token")
                        runCatching { call(service, 2) { it.writeString(request.toString()) }.let { response -> try {
                            val result = JSONObject(response.readString().orEmpty())
                            val success = result.optString("status") == "success"
                            log("guidance query cmd=$cmd success=$success error=${result.optInt("errorCode", 0)}")
                        } finally { response.recycle() } } }
                    }
                } catch (error: Exception) {
                    log("registration error=${error.javaClass.simpleName}")
                    main.post { retry(this, "registration failed") }
                }
            }
            fun retire() {
                retired = true; authenticated = false
                AmapLinkNavigation.clear(navigationToken)
                state.invalidate(token)
                main.removeCallbacks(watchdog)
                pendingFds.forEach { runCatching { it.close() } }; pendingFds.clear()
                val service = remote; val wasRegistered = registered
                registered = false; remote = null
                if (service != null && wasRegistered) runCatching { worker.execute {
                    runCatching { call(service, 4) { it.writeStrongBinder(callback) }.recycle() }
                } }
                if (bound) { bound = false; runCatching { context.unbindService(connection) } }
            }
        }
        private fun call(target: IBinder, code: Int, write: (Parcel) -> Unit = {}): Parcel {
            val request = Parcel.obtain(); val reply = Parcel.obtain()
            try {
                request.writeInterfaceToken(CONTROL); write(request)
                check(target.transact(code, request, reply, 0)); reply.readException()
                return reply
            } catch (error: Exception) { reply.recycle(); throw error }
            finally { request.recycle() }
        }
        private fun receive(message: LinkPayload.Message, navigationToken: Long, completedAt: Long, payload: LinkPayload): Boolean {
            val raw = message.text
            val text = LinkEnvelope.decode(raw) ?: run { log("callback envelope invalid bytes=${raw.length}"); return false }
            val json = JSONObject(text)
            if (json.optInt("bizType") == 113 && io.github.hypercar.settings.SettingsStore.debugLogEnabled && mapDiagnosticLines < 64) {
                val items = runCatching { org.json.JSONArray(json.optString("datas")) }.getOrNull()
                if (items != null) for (i in 0 until minOf(items.length(), 64)) {
                    val item = items.optJSONObject(i) ?: continue
                    val type = item.optInt("type", -1)
                    val value = item.opt("data")
                    val data = value as? JSONObject ?: (value as? String)?.let { LinkJson.objectValue(it) }
                    val diagnostic = MapNavigationDiagnostic.event(type, data) ?: continue
                    if (mapDiagnosticValues[type] != diagnostic && mapDiagnosticLines < 64) {
                        mapDiagnosticValues[type] = diagnostic
                        mapDiagnosticLines++
                        HyperCarRepo.log("MAP-NAV-EVENT: $diagnostic")
                    }
                }
            }
            if (json.optInt("bizType") == 113 && navigationToken != 0L &&
                (HyperCarRepo.mapNavigationAllowed || HyperCarRepo.carLifeLinkTripAllowed)) {
                val items = runCatching { org.json.JSONArray(json.optString("datas")) }.getOrNull() ?: return false
                val now = android.os.SystemClock.elapsedRealtime()
                var changed = false
                for (i in 0 until items.length()) {
                    val item = items.optJSONObject(i) ?: continue
                    val value = item.opt("data")
                    val data = value as? JSONObject ?: (value as? String)?.let { LinkJson.objectValue(it) }
                    val type = item.optInt("type", -1)
                    // Count down from arrival, including time queued behind a large route payload.
                    val accepted = payload.dispatch(message, type, data) { stamp, kind, value ->
                        AmapLinkNavigation.accept(navigationToken, kind, value, now, completedAt, stamp, payload)
                    }
                    if (payload.rejected(message)) break
                    if (accepted && type == 200) {
                        val action = data?.opt("action")?.toString()?.toIntOrNull()
                        val arrived = data?.opt("isArrived")?.toString()?.takeIf {
                            it.equals("true", true) || it.equals("false", true) || it == "0" || it == "1"
                        }
                        log("navigation end type=200 action=${action ?: "unknown"} isArrived=${arrived ?: "unknown"} state=${AmapLinkNavigation.snapshot()?.state}")
                    }
                    changed = accepted || changed
                }
                if (changed && now >= nextGuidanceLogAt) {
                    nextGuidanceLogAt = now + 5000
                    val cue = AmapLinkNavigation.snapshot()
                    log("guidance state=${cue?.state} maneuver=${cue?.maneuver} distance=${cue?.distanceMeters}m " +
                        "nextRoadPresent=${!cue?.nextRoad.isNullOrBlank()} etaPresent=${cue?.estimatedArrivalEpochSeconds != null} " +
                        "remainingPresent=${cue?.remainingDistanceMeters != null} lanes=${cue?.lanes?.size ?: 0}; road text omitted")
                }
            }
            count++
            if (count <= 10 || count and (count - 1) == 0) {
                log("callback=$count ${MapNavigationDiagnostic.envelope(json)}")
            }
            return true
        }
        fun close() {
            if (closed) return
            closed = true
            state.close()
            pendingFds.forEach { runCatching { it.close() } }; pendingFds.clear()
            main.post {
                main.removeCallbacks(retry)
                current?.retire(); current = null
                worker.shutdown()
            }
        }
    }
}
