package io.github.hypercar.carui

import android.content.ComponentCallbacks
import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.os.Handler
import android.os.Looper
import android.view.Surface
import io.github.hypercar.R
import io.github.hypercar.core.CodecSurfaceBridge
import io.github.hypercar.core.MapProjectionStatistics
import io.github.hypercar.session.HyperCarRepo
import io.github.hypercar.spike.SpikeCaster
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** Buttons are part of the encoded map frame. Android can hide application overlay windows. */
internal class MapHomeOverlay(
    private val context: Context, private val caster: SpikeCaster, output: Surface,
    private val width: Int, private val height: Int, fps: Int, private val provider: MapProvider,
    private val onFailure: (Exception) -> Unit,
) : AutoCloseable {
    private val performance = MapProjectionStatistics()
    private val bridge = CodecSurfaceBridge(output, width, height, width, height,
        projectionFps = fps, projectionStatistics = performance, projectionFailure = onFailure)
    init {
        caster.mapProjectionStatistics = performance
    }
    val inputSurface get() = bridge.input
    internal val gpuBridge: CodecSurfaceBridge get() = bridge
    fun prioritizeAfterTouch(issuedAtNs: Long) = bridge.prioritizeProjectionAfterTouch(issuedAtNs)
    fun refreshFrame(dispatched: (() -> Unit)? = null, current: () -> Boolean = { true }): Boolean {
        val run = performance.currentRun ?: return false
        return current() && bridge.refreshProjectionFrame(run, current, dispatched)
    }
    fun retireFrames() {
        stopPerformanceSampling()
        bridge.retireProjection()
    }
    val lastFrameAtMs get() = bridge.lastProjectionFrameAtMs.takeIf { it > 0L }
    val firstFrameAtMs get() = bridge.firstProjectionFrameAtMs.takeIf { it > 0L }
    @Volatile var input: MapOverlayInput? = null
        private set
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var closed = false
    private val hide = Runnable { synchronized(this) { if (!closed && call == null && !voice.visible) bridge.setOverlayVisible(false) } }
    private val scope = CoroutineScope(Dispatchers.Default)
    private val performanceLock = Any()
    private var performanceJob: Job? = null
    private lateinit var placement: MapButtonPlacement
    private var previouslyShown = false
    @Volatile private var focused: MapControl? = null
    private var call: CarCallPopup? = null
    private var callFocus: CarCallAction? = null
    private var voice: io.github.hypercar.voice.VoiceUiState = io.github.hypercar.voice.VoiceUiState()
    private var lastVoiceDrawMs = 0L
    @Volatile var shownCall: MapCallPopup? = null
        private set

    private var drawnLocales = context.resources.configuration.locales
    private var observingLocale = false
    private val localeChanges = object : ComponentCallbacks {
        override fun onLowMemory() = Unit
        override fun onConfigurationChanged(newConfig: Configuration) {
            synchronized(this@MapHomeOverlay) {
                if (!closed && drawnLocales != newConfig.locales) {
                    drawnLocales = newConfig.locales
                    redrawSafely()
                }
            }
        }
    }

    fun startPerformanceSampling() = synchronized(performanceLock) {
        performanceJob?.cancel()
        val run = performance.currentRun ?: return@synchronized
        performanceJob = scope.launch {
            var windowStartNs = run.awaitFirstFrame()
            while (isActive) {
                val remaining = windowStartNs + MapProjectionStatistics.WINDOW_NS - System.nanoTime()
                if (remaining > 0) delay((remaining + 999_999L) / 1_000_000L)
                synchronized(performanceLock) {
                    if (!isActive || performance.currentRun !== run) return@launch
                    val now = System.nanoTime()
                    if (now - windowStartNs < MapProjectionStatistics.WINDOW_NS) return@synchronized
                    val sample = performance.sample(run, windowStartNs, now) ?: return@launch
                    windowStartNs = sample.startedAtNs + sample.elapsedNs
                    logPerformance(run, sample, final = false)
                }
            }
        }
    }

    fun stopPerformanceSampling() = synchronized(performanceLock) {
        performanceJob?.cancel()
        performanceJob = null
        val run = performance.currentRun ?: return@synchronized
        val sample = performance.finish(run) ?: return@synchronized
        logPerformance(run, sample, final = true)
    }

    private fun logPerformance(run: MapProjectionStatistics.Run, sample: MapProjectionStatistics.Window, final: Boolean) {
        val composite = sample.compositeUs
        val submit = sample.encoderSubmitUs
        // A partial final window preserves counts, but its rate can be dominated by the cutoff.
        fun fps(frames: Long) = if (sample.elapsedNs >= MapProjectionStatistics.WINDOW_NS) sample.fps(frames).toString() else "na"
        HyperCarRepo.log("CARUI-MAP-PERF: provider=${provider.id} canvas=${width}x$height " +
            "engine=${run.engineToken} runStartMonoNs=${run.startedAtNs} " +
            "windowStartMonoMs=${sample.startedAtNs / 1_000_000} final=$final " +
            "sourceCallbackFps=${fps(sample.sourceFrames)} compositeFps=${fps(sample.compositeFrames)} " +
            "encodedFps=${fps(sample.encodedFrames)} sourceCallbacks=${sample.sourceFrames} " +
            "compositeFrames=${sample.compositeFrames} encodedFrames=${sample.encodedFrames} " +
            "sampleMs=${sample.elapsedNs / 1_000_000} " +
            "compositeAvgUs=${composite?.average ?: "na"} compositeMaxUs=${composite?.max ?: "na"} " +
            "encoderSubmitAvgUs=${submit?.average ?: "na"} encoderSubmitMaxUs=${submit?.max ?: "na"}")
    }

    @Synchronized fun attach(withReset: Boolean) {
        placement = MapButtonPlacement(CarDisplayLayout.contentBounds(width, height), withReset,
            CarUiSettings.mapButtonPosition())
        if (provider.needsNightShade(true)) {
            bridge.setMapNight(provider.needsNightShade(CarReceiverUi.state.value.effectiveMapNight))
            scope.launch {
                CarReceiverUi.state.collect { bridge.setMapNight(provider.needsNightShade(it.effectiveMapNight)) }
            }
        }
        context.applicationContext.registerComponentCallbacks(localeChanges)
        observingLocale = true
        call = CarCallPopup.current(context)
        redraw()
        scope.launch {
            CarDisplayLayout.state.collect { display ->
                // Renegotiation clears the declaration before the receiver sends its next one.
                val bounds = display?.contentBounds(width, height) ?: return@collect
                synchronized(this@MapHomeOverlay) {
                    if (!closed && placement.resize(bounds)) {
                        redrawSafely()
                    }
                }
            }
        }
        scope.launch {
            CarCallPopup.updates(context).collect { next ->
                synchronized(this@MapHomeOverlay) {
                    if (!closed && next != call) {
                        callFocus = null
                        call = next
                        focused = null
                        placement.endDrag(false)
                        redrawSafely()
                        peek()
                    }
                }
            }
        }
        scope.launch {
            io.github.hypercar.voice.VoiceAssistantController.state.collect { next ->
                synchronized(this@MapHomeOverlay) {
                    if (closed) return@collect
                    val prev = voice
                    val contentChanged = next.stage != prev.stage ||
                        next.transcript != prev.transcript ||
                        next.reply != prev.reply ||
                        next.error != prev.error ||
                        next.micSource != prev.micSource
                    val now = android.os.SystemClock.uptimeMillis()
                    val levelChanged = next.stage == io.github.hypercar.voice.VoiceStage.LISTENING &&
                        kotlin.math.abs(next.level - prev.level) >= 0.08f &&
                        now - lastVoiceDrawMs >= 120L
                    if (contentChanged || levelChanged) {
                        voice = next
                        lastVoiceDrawMs = now
                        if (call == null) {
                            redrawSafely()
                            peek(hold = next.visible)
                        }
                    }
                }
            }
        }
        peek()
    }

    private fun redrawSafely() = try { redraw() } catch (error: Exception) { onFailure(error) }

    private fun redraw() {
        val currentCall = call
        if (currentCall != null) {
            val popup = MapCallPopup.layout(currentCall, CarDisplayLayout.contentBounds(width, height))
            val b = popup.bounds
            val bitmap = Bitmap.createBitmap(b.width, b.height, Bitmap.Config.ARGB_8888)
            try {
                popup.draw(context, Canvas(bitmap), callFocus)
                synchronized(bridge) {
                    input = null
                    shownCall = null
                    bridge.installOverlay(bitmap, b.x, b.y) { shown, _, _ ->
                        shownCall = popup.takeIf { shown }
                        caster.requestSyncFrame()
                    }
                    bridge.setOverlayVisible(true)
                }
            } finally { bitmap.recycle() }
            return
        }
        if (voice.visible) {
            drawVoiceOverlay(voice)
            return
        }
        install(placement.layout)
    }

    private fun drawVoiceOverlay(state: io.github.hypercar.voice.VoiceUiState) {
        val safe = CarDisplayLayout.contentBounds(width, height)
        val scale = minOf(safe.width / 1920f, safe.height / 720f).coerceIn(0.65f, 1.8f)
        val panelW = (safe.width * 0.54f).toInt().coerceIn(320, safe.width - 32)
        val padH = (28f * scale).toInt()
        val padV = (22f * scale).toInt()

        val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 30f * scale
            isFakeBoldText = true
        }
        val badgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xD8E2E8F0.toInt()
            textSize = 22f * scale
        }
        val inputPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 34f * scale
        }
        val replyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xE6E2FBE7.toInt()
            textSize = 28f * scale
        }
        val errPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFFF8A80.toInt()
            textSize = 24f * scale
        }

        val stageColor = when (state.stage) {
            io.github.hypercar.voice.VoiceStage.LISTENING -> 0xFF1E90FF.toInt()
            io.github.hypercar.voice.VoiceStage.RECOGNIZING -> 0xFF7B51EB.toInt()
            io.github.hypercar.voice.VoiceStage.THINKING -> 0xFF00BFA5.toInt()
            io.github.hypercar.voice.VoiceStage.SPEAKING -> 0xFF22C55E.toInt()
            io.github.hypercar.voice.VoiceStage.ERROR -> 0xFFEF4444.toInt()
            io.github.hypercar.voice.VoiceStage.IDLE -> 0xFF1E90FF.toInt()
        }
        val stageLabel = when (state.stage) {
            io.github.hypercar.voice.VoiceStage.LISTENING -> context.getString(R.string.car_voice_listening)
            io.github.hypercar.voice.VoiceStage.RECOGNIZING -> context.getString(R.string.car_voice_recognizing)
            io.github.hypercar.voice.VoiceStage.THINKING -> context.getString(R.string.car_voice_thinking)
            io.github.hypercar.voice.VoiceStage.SPEAKING -> context.getString(R.string.car_voice_speaking)
            io.github.hypercar.voice.VoiceStage.ERROR -> context.getString(R.string.car_voice_error)
            io.github.hypercar.voice.VoiceStage.IDLE -> ""
        }
        val micLabel = if (state.micSource == io.github.hypercar.voice.VoiceMicSource.CAR) {
            context.getString(R.string.car_voice_mic_car)
        } else {
            context.getString(R.string.car_voice_mic_phone)
        }

        val innerW = (panelW - padH * 2).toFloat()
        val inputLine = when {
            state.transcript.isNotBlank() -> "${context.getString(R.string.car_voice_input_label)}：${state.transcript}"
            state.stage == io.github.hypercar.voice.VoiceStage.LISTENING -> context.getString(R.string.car_voice_listen_hint)
            else -> ""
        }
        val replyLine = state.reply.takeIf { it.isNotBlank() }
            ?.let { "${context.getString(R.string.car_voice_output_label)}：$it" }
            .orEmpty()

        var contentH = padV + (36f * scale).toInt()
        if (state.stage == io.github.hypercar.voice.VoiceStage.LISTENING) contentH += (18f * scale).toInt()
        if (inputLine.isNotBlank()) contentH += (44f * scale).toInt()
        if (replyLine.isNotBlank()) contentH += (42f * scale).toInt()
        if (state.error.isNotBlank()) contentH += (36f * scale).toInt()
        contentH += padV
        val panelH = contentH.coerceAtMost(safe.height - 32)

        val bitmap = Bitmap.createBitmap(panelW, panelH, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(bitmap)
            val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
            bgPaint.color = 0xE6141821.toInt()
            val radius = 24f * scale
            canvas.drawRoundRect(0f, 0f, panelW.toFloat(), panelH.toFloat(), radius, radius, bgPaint)
            bgPaint.style = Paint.Style.STROKE
            bgPaint.strokeWidth = 2f * scale
            bgPaint.color = 0x44FFFFFF
            canvas.drawRoundRect(1f, 1f, panelW - 1f, panelH - 1f, radius, radius, bgPaint)
            bgPaint.style = Paint.Style.FILL

            var y = padV.toFloat()
            // Stage dot + title + mic badge
            bgPaint.color = stageColor
            val dotR = 8f * scale
            canvas.drawCircle(padH + dotR, y + 18f * scale, dotR, bgPaint)
            canvas.drawText(stageLabel, padH + dotR * 2 + 12f * scale, y + 26f * scale, titlePaint)
            val badgeW = badgePaint.measureText(micLabel)
            canvas.drawText(micLabel, panelW - padH - badgeW, y + 24f * scale, badgePaint)
            y += 38f * scale

            // Audio level bar while listening
            if (state.stage == io.github.hypercar.voice.VoiceStage.LISTENING) {
                val barH = 6f * scale
                bgPaint.color = 0x33FFFFFF
                canvas.drawRoundRect(padH.toFloat(), y, padH + innerW, y + barH, barH / 2, barH / 2, bgPaint)
                bgPaint.color = stageColor
                val fillW = innerW * state.level.coerceIn(0.06f, 1f)
                canvas.drawRoundRect(padH.toFloat(), y, padH + fillW, y + barH, barH / 2, barH / 2, bgPaint)
                y += 18f * scale
            }

            if (inputLine.isNotBlank()) {
                val p = if (state.transcript.isNotBlank()) inputPaint else badgePaint
                canvas.drawText(ellipsizeText(inputLine, p, innerW), padH.toFloat(), y + 28f * scale, p)
                y += 44f * scale
            }
            if (replyLine.isNotBlank()) {
                canvas.drawText(ellipsizeText(replyLine, replyPaint, innerW), padH.toFloat(), y + 26f * scale, replyPaint)
                y += 42f * scale
            }
            if (state.error.isNotBlank()) {
                canvas.drawText(ellipsizeText(state.error, errPaint, innerW), padH.toFloat(), y + 24f * scale, errPaint)
            }

            val left = safe.x + (safe.width - panelW) / 2
            val top = safe.y + (20f * scale).toInt()
            synchronized(bridge) {
                input = null
                shownCall = null
                bridge.installOverlay(bitmap, left, top) { _, _, _ ->
                    caster.requestSyncFrame()
                }
                bridge.setOverlayVisible(true)
            }
        } finally {
            bitmap.recycle()
        }
    }

    private fun ellipsizeText(text: String, paint: Paint, maxWidth: Float): String {
        if (paint.measureText(text) <= maxWidth) return text
        val suffix = "…"
        val suffixW = paint.measureText(suffix)
        var end = text.length
        while (end > 1 && paint.measureText(text, 0, end) + suffixW > maxWidth) end--
        return text.substring(0, end) + suffix
    }

    private fun install(layout: MapControlBar) {
        val first = layout.buttons.values.first()
        val last = layout.buttons.values.last()
        val bitmap = Bitmap.createBitmap(first.width, last.bottom - first.y, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(bitmap)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG)
            for ((control, bounds) in layout.buttons) {
                canvas.save()
                canvas.translate(0f, (bounds.y - first.y).toFloat())
                val size = bounds.width.toFloat()
                paint.color = 0xCF171B24.toInt()
                canvas.drawRoundRect(0f, 0f, size, size, size * .25f, size * .25f, paint)
                if (focused == control) {
                    paint.style = Paint.Style.STROKE
                    paint.color = Color.WHITE
                    paint.strokeWidth = 4f
                    canvas.drawRoundRect(3f, 3f, size - 3f, size - 3f, size * .23f, size * .23f, paint)
                    paint.style = Paint.Style.FILL
                }
                paint.color = Color.WHITE
                if (control == MapControl.RESET) {
                    paint.textAlign = Paint.Align.CENTER
                    paint.textSize = size * .28f
                    val firstLine = context.getString(R.string.car_reset_top)
                    val secondLine = context.getString(R.string.car_reset_bottom)
                    val textWidth = maxOf(paint.measureText(firstLine), paint.measureText(secondLine))
                    if (textWidth > size * .88f) paint.textSize *= size * .88f / textWidth
                    val middle = size * .5f - (paint.ascent() + paint.descent()) / 2
                    canvas.drawText(firstLine, size * .5f, middle - size * .16f, paint)
                    canvas.drawText(secondLine, size * .5f, middle + size * .16f, paint)
                } else {
                    canvas.scale(size, size)
                    val house = Path().apply {
                        moveTo(.18f, .47f); lineTo(.5f, .19f); lineTo(.82f, .47f)
                        lineTo(.76f, .47f); lineTo(.76f, .79f); lineTo(.55f, .79f)
                        lineTo(.55f, .59f); lineTo(.45f, .59f); lineTo(.45f, .79f)
                        lineTo(.24f, .79f); lineTo(.24f, .47f); close()
                    }
                    canvas.drawPath(house, paint)
                }
                canvas.restore()
            }
            synchronized(bridge) {
                shownCall = null
                input = MapOverlayInput(caster, layout)
                bridge.installOverlay(bitmap, first.x, first.y) { shown, left, top ->
                    input = MapOverlayInput(caster, layout.at(left, top), if (shown) layout.buttons.keys else emptySet())
                    if (shown != previouslyShown) caster.requestSyncFrame()
                    previouslyShown = shown
                }
            }
        } finally { bitmap.recycle() }
    }

    @Synchronized fun giveFocus(request: ReceiverFocus): Boolean {
        if (closed || !::placement.isInitialized || call != null) return false
        focused = request.target(placement.layout.buttons, width, height) ?: return false
        install(placement.layout)
        peek(hold = true)
        return true
    }

    @Synchronized fun key(key: CarConsoleKey, activate: (MapControl) -> Unit): Boolean {
        val selected = focused ?: return false
        if (closed) return false
        val buttons = placement.layout.buttons.keys.toList()
        when (key) {
            CarConsoleKey.SELECT -> if (selected in input?.drawn.orEmpty()) activate(selected)
            CarConsoleKey.NEXT, CarConsoleKey.DOWN, CarConsoleKey.PREVIOUS, CarConsoleKey.UP -> {
                val step = if (key == CarConsoleKey.NEXT || key == CarConsoleKey.DOWN) 1 else -1
                val next = buttons.indexOf(selected) + step
                if (next !in buttons.indices) {
                    val heading = when (key) {
                        CarConsoleKey.UP -> 1
                        CarConsoleKey.DOWN -> 2
                        CarConsoleKey.NEXT -> 16
                        else -> 32
                    }
                    input?.layout?.buttons?.get(selected)?.let {
                        if (CarReceiverUi.offerFocus(it, width, height, heading)) return true
                    }
                }
                focused = buttons[next.coerceIn(buttons.indices)]
                install(placement.layout)
                peek(hold = true)
            }
            else -> {
                val heading = when (key) { CarConsoleKey.LEFT -> 4; CarConsoleKey.RIGHT -> 8; else -> 0 }
                val rect = input?.layout?.buttons?.get(selected)
                if (heading != 0 && rect != null && CarReceiverUi.offerFocus(rect, width, height, heading)) return true
                clearFocus()
                return false
            }
        }
        return true
    }

    @Synchronized fun callKey(key: CarConsoleKey, activate: (CarCallPopup, CarCallAction) -> Unit): Boolean {
        val popup = call ?: return false
        val actions = popup.actions
        if (closed || actions.isEmpty()) return false
        when (key) {
            CarConsoleKey.SELECT -> callFocus?.let { action ->
                if (shownCall?.call == popup) activate(popup, action)
            }
            CarConsoleKey.NEXT, CarConsoleKey.DOWN, CarConsoleKey.PREVIOUS, CarConsoleKey.UP -> {
                val step = if (key == CarConsoleKey.NEXT || key == CarConsoleKey.DOWN) 1 else -1
                val index = callFocus?.let { actions.indexOf(it) + step } ?: 0
                callFocus = actions[index.coerceIn(actions.indices)]
                redrawSafely()
            }
            else -> return false
        }
        return true
    }

    @Synchronized fun clearFocus() {
        if (focused == null || closed) return
        focused = null
        install(placement.layout)
        peek()
    }

    @Synchronized fun move(dx: Int, dy: Int, save: Boolean = false) {
        if (closed || call != null) return
        placement.dragBy(dx, dy)
        if (save) placement.endDrag(true)?.let(CarUiSettings::saveMapButtonPosition)
        bridge.moveOverlay(placement.layout.left, placement.layout.top)
    }

    @Synchronized fun cancelDrag() {
        if (closed || call != null) return
        placement.endDrag(false)
        bridge.moveOverlay(placement.layout.left, placement.layout.top)
    }

    fun peek(hold: Boolean = false) {
        main.post {
            synchronized(this) {
                if (!closed) {
                    bridge.setOverlayVisible(true)
                    main.removeCallbacks(hide)
                    if (!hold && call == null && !voice.visible) main.postDelayed(hide, 4000)
                }
            }
        }
    }

    @Synchronized override fun close() {
        closed = true
        stopPerformanceSampling()
        caster.mapProjectionStatistics = null
        if (observingLocale) {
            context.applicationContext.unregisterComponentCallbacks(localeChanges)
            observingLocale = false
        }
        scope.cancel()
        main.removeCallbacks(hide)
        bridge.close()
        input = null
        shownCall = null
    }
}
