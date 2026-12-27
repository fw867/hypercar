package io.github.hypercar.core

import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.opengl.*
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** GPU-only scaling between hardware codecs; no decoded YUV readback. */
internal class CodecSurfaceBridge(output: Surface, private val sw: Int, private val sh: Int,
                                  private val tw: Int, private val th: Int,
                                  projectionFps: Int? = null,
                                  private val projectionStatistics: MapProjectionStatistics? = null,
                                  private val projectionFailure: ((Exception) -> Unit)? = null) : AutoCloseable {
    private var display = EGL14.EGL_NO_DISPLAY
    private var eglConfig: EGLConfig? = null
    private var context = EGL14.EGL_NO_CONTEXT
    private var window = EGL14.EGL_NO_SURFACE
    private var texture: SurfaceTexture? = null
    private var program = 0
    private var textureId = 0
    private var overlayId = 0
    private var overlayBounds = FloatArray(4)
    private var clusterProgram = 0
    private var clusterSurfaceRef: Surface? = null
    private var clusterWindow = EGL14.EGL_NO_SURFACE
    private val clusterBanner = ClusterTexture(1, "banner", "bannerRect")
    private val clusterCompass = ClusterTexture(2, "compass", "compassRect")
    private val clusterVertices = ByteBuffer.allocateDirect(16 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
    private val frameSignal = Object()
    @Volatile private var latestMapFrameSeq = 0L
    private var mapNight = false
    private var showOverlay = false
    private var presentedOverlay: Boolean? = null
    private var onPresented: ((Boolean, Int, Int) -> Unit)? = null
    @Volatile private var worker: Handler? = null
    @Volatile private var requestedOrigin = 0 to 0
    private var presentedOrigin = 0 to 0
    private val projectionCadence = projectionFps?.let(::MapCompositeCadence)
    @Volatile private var projectionRetired = false
    private var projectionPending = false
    private var projectionPendingAtNs = 0L
    private var projectionPendingEpoch = 0L
    private var projectionTimestampNs = 0L
    private val touchFramePriority = MapTouchFramePriority()
    private val clusterSource = ClusterSourceFrame()
    private val drawPendingProjection = Runnable { synchronized(this) { renderPendingProjectionIfDue() } }
    private val redrawPosition = Runnable {
        synchronized(this) {
            if (hasFrame && requestedOrigin != presentedOrigin) renderProjection(overlayChanged = true)
        }
    }
    private var hasFrame = false
    @Volatile var lastProjectionFrameAtMs = 0L
        private set
    @Volatile var firstProjectionFrameAtMs = 0L
        private set
    private var failed = false
    private var thread: HandlerThread? = null
    private val available = LinkedBlockingQueue<Boolean>(1)
    private val canvasFrames = CanvasFrameLatch()
    private var decoderSurface: Surface? = null
    val input: Surface get() = checkNotNull(decoderSurface)
    private val matrix = FloatArray(16)
    private val vertices = ByteBuffer.allocateDirect(16 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
        put(floatArrayOf(-1f,-1f,0f,0f, 1f,-1f,1f,0f, -1f,1f,0f,1f, 1f,1f,1f,1f)); position(0)
    }
    init {
        try {
            display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            check(EGL14.eglInitialize(display, IntArray(2), 0, IntArray(2), 0))
            val configs = arrayOfNulls<EGLConfig>(1)
            check(EGL14.eglChooseConfig(display, intArrayOf(EGL14.EGL_RED_SIZE,8,EGL14.EGL_GREEN_SIZE,8,EGL14.EGL_BLUE_SIZE,8,
                EGL14.EGL_RENDERABLE_TYPE,EGL14.EGL_OPENGL_ES2_BIT,EGL14.EGL_SURFACE_TYPE,EGL14.EGL_WINDOW_BIT,0x3142,1,EGL14.EGL_NONE),0,configs,0,1,IntArray(1),0))
            val config = checkNotNull(configs[0])
            eglConfig = config
            context = EGL14.eglCreateContext(display,config,EGL14.EGL_NO_CONTEXT,intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION,2,EGL14.EGL_NONE),0)
            window = EGL14.eglCreateWindowSurface(display,config,output,intArrayOf(EGL14.EGL_NONE),0)
            current()
            fun shader(kind: Int, source: String): Int {
                val id=GLES20.glCreateShader(kind)
                try { GLES20.glShaderSource(id,source); GLES20.glCompileShader(id)
                    val status=IntArray(1);GLES20.glGetShaderiv(id,GLES20.GL_COMPILE_STATUS,status,0)
                    check(status[0]!=0) { GLES20.glGetShaderInfoLog(id) }; return id
                } catch(e:Exception){GLES20.glDeleteShader(id);throw e}
            }
            val vs=shader(GLES20.GL_VERTEX_SHADER,"attribute vec4 p; attribute vec2 uv; uniform mat4 m; varying vec2 t; void main(){gl_Position=p;t=(m*vec4(uv,0.,1.)).xy;}")
            val fs=try {shader(GLES20.GL_FRAGMENT_SHADER, if (projectionFailure != null) """
                #extension GL_OES_EGL_image_external : require
                precision highp float;
                uniform samplerExternalOES image;
                uniform sampler2D toolbar;
                uniform vec4 bounds;
                uniform bool showToolbar;
                uniform float mapBrightness;
                varying vec2 t;
                void main(){
                    vec3 map = texture2D(image,t).rgb * mapBrightness;
                    vec2 pixel = gl_FragCoord.xy - bounds.xy;
                    if (showToolbar && all(greaterThanEqual(pixel,vec2(0.))) && all(lessThan(pixel,bounds.zw))) {
                        vec2 uv = pixel / bounds.zw;
                        vec4 button = texture2D(toolbar,vec2(uv.x,1.-uv.y));
                        map = button.rgb + map * (1.-button.a);
                    }
                    gl_FragColor = vec4(map,1.);
                }
            """.trimIndent() else """
                #extension GL_OES_EGL_image_external : require
                precision mediump float;
                uniform samplerExternalOES image; uniform vec2 stepSize; uniform float sharp;
                varying vec2 t;
                void main(){vec3 c=texture2D(image,t).rgb;
                  vec3 n=(texture2D(image,t+vec2(stepSize.x,0.)).rgb+texture2D(image,t-vec2(stepSize.x,0.)).rgb+
                          texture2D(image,t+vec2(0.,stepSize.y)).rgb+texture2D(image,t-vec2(0.,stepSize.y)).rgb)*.25;
                  gl_FragColor=vec4(clamp(c+sharp*(c-n),0.,1.),1.);}
            """.trimIndent())}catch(e:Exception){GLES20.glDeleteShader(vs);throw e}
            program=GLES20.glCreateProgram();GLES20.glAttachShader(program,vs);GLES20.glAttachShader(program,fs);GLES20.glLinkProgram(program)
            GLES20.glDeleteShader(vs);GLES20.glDeleteShader(fs)
            val status=IntArray(1);GLES20.glGetProgramiv(program,GLES20.GL_LINK_STATUS,status,0)
            check(status[0]!=0) { GLES20.glGetProgramInfoLog(program) }
            val ids=IntArray(1);GLES20.glGenTextures(1,ids,0);textureId=ids[0]
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,textureId)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,GLES20.GL_TEXTURE_MIN_FILTER,GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,GLES20.GL_TEXTURE_MAG_FILTER,GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,GLES20.GL_TEXTURE_WRAP_S,GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,GLES20.GL_TEXTURE_WRAP_T,GLES20.GL_CLAMP_TO_EDGE)
            thread=HandlerThread(if (projectionFailure == null) "CarWithCodecSurface" else "MapVideoSurface").also { it.start() }
            worker = Handler(checkNotNull(thread).looper)
            texture=SurfaceTexture(textureId).also { tex -> tex.setDefaultBufferSize(sw,sh)
                tex.setOnFrameAvailableListener({
                    if (projectionFailure == null) available.offer(true) else onProjectionFrameAvailable(0L)
                }, worker) }
            decoderSurface=Surface(checkNotNull(texture))
            detach()
        } catch(error:Exception){close();throw error}
    }
    private fun current(){check(EGL14.eglMakeCurrent(display,window,window,context)){"Codec EGL makeCurrent failed"}}
    private fun detach(){EGL14.eglMakeCurrent(display,EGL14.EGL_NO_SURFACE,EGL14.EGL_NO_SURFACE,EGL14.EGL_NO_CONTEXT)}
    fun render(pts: Long, content: TranscodeRect? = null, sourceWidth: Int = sw, sourceHeight: Int = sh) {
        check(available.poll(250,TimeUnit.MILLISECONDS)!=null){"Decoder Surface frame timeout"}
        draw(pts * 1000, true, content, sourceWidth, sourceHeight)
    }

    // Instrument maps have one synchronous canvas producer. If a draw timed out, latch
    // that outstanding buffer without putting it into the encoder before posting another.
    fun renderFreshCanvas(pts: Long, probe: ClusterPixelProbe.Sample?, paint: (android.graphics.Canvas) -> Unit): Boolean {
        if (canvasFrames.pending && !awaitCanvasFrame(pts, encode = false)) return false
        val surface = input
        val canvas = surface.lockCanvas(null)
        try {
            paint(canvas)
        } finally {
            surface.unlockCanvasAndPost(canvas)
            canvasFrames.posted()
        }
        return awaitCanvasFrame(pts, encode = true, probe)
    }

    private fun awaitCanvasFrame(pts: Long, encode: Boolean, probe: ClusterPixelProbe.Sample? = null): Boolean {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(250)
        while (true) {
            val remaining = deadline - System.nanoTime()
            if (remaining <= 0 || available.poll(remaining, TimeUnit.NANOSECONDS) == null) return false
            if (draw(pts * 1000, true, canvasFrame = true, encode = encode, probe = probe)) return true
        }
    }

    /** Replace toolbar geometry and its hit-test callback together, even on a static map. */
    @Synchronized fun installOverlay(bitmap: Bitmap, x: Int, y: Int, presented: (Boolean, Int, Int) -> Unit) {
        check(projectionFailure != null)
        if (projectionRetired) return
        current()
        try {
            if (overlayId == 0) {
                val ids = IntArray(1)
                GLES20.glGenTextures(1, ids, 0)
                overlayId = ids[0]
            }
            GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, overlayId)
            for (parameter in listOf(GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_TEXTURE_MAG_FILTER))
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, parameter, GLES20.GL_LINEAR)
            for (parameter in listOf(GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_TEXTURE_WRAP_T))
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, parameter, GLES20.GL_CLAMP_TO_EDGE)
            GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bitmap, 0)
            check(GLES20.glGetError() == GLES20.GL_NO_ERROR) { "map overlay upload failed" }
            overlayBounds = floatArrayOf(x.toFloat(), (th - y - bitmap.height).toFloat(),
                bitmap.width.toFloat(), bitmap.height.toFloat())
            requestedOrigin = x to y
            onPresented = presented
            presentedOverlay = null
        } finally { detach() }
        if (hasFrame) renderProjection(overlayChanged = true)
    }

    fun moveOverlay(x: Int, y: Int) {
        if (projectionRetired || (requestedOrigin.first == x && requestedOrigin.second == y)) return
        requestedOrigin = x to y
        worker?.let { it.removeCallbacks(redrawPosition); it.post(redrawPosition) }
    }

    fun setMapNight(night: Boolean) {
        worker?.post {
            synchronized(this) {
                if (!projectionRetired && texture != null && mapNight != night) {
                    mapNight = night
                    if (hasFrame) renderProjection(overlayChanged = true)
                }
            }
        }
    }

    fun setOverlayVisible(visible: Boolean) {
        worker?.post {
            synchronized(this) {
                if (!projectionRetired && texture != null && showOverlay != visible) {
                    showOverlay = visible
                    if (hasFrame) renderProjection(overlayChanged = true)
                }
            }
        }
    }

    fun prioritizeProjectionAfterTouch(issuedAtNs: Long) {
        worker?.post {
            synchronized(this) {
                if (projectionRetired || texture == null || failed) return@synchronized
                touchFramePriority.request(issuedAtNs)
                renderPendingProjectionIfDue()
            }
        }
    }

    /** Wake a static map when a replacement video stream needs a fresh keyframe. */
    fun refreshProjectionFrame(run: MapProjectionStatistics.Run, stillCurrent: () -> Boolean,
                               dispatched: (() -> Unit)? = null): Boolean =
        worker?.post {
            synchronized(this) {
                // The page or lock state can change while a previous eglSwapBuffers is blocked.
                if (hasFrame && !projectionRetired && projectionStatistics?.acceptsRefresh(run, stillCurrent) == true) {
                    renderProjection(overlayChanged = true, refreshRun = run, dispatched = dispatched)
                }
            }
        } == true

    @Synchronized private fun onProjectionFrameAvailable(epoch: Long) {
        if (projectionRetired || texture == null || failed) return
        if (!clusterSource.acceptsCallback(epoch, projectionPendingEpoch)) return
        projectionPending = true
        projectionPendingAtNs = System.nanoTime()
        projectionPendingEpoch = epoch
        // Count source callbacks before cadence can merge them into one composition.
        projectionStatistics?.sourceFrame(projectionPendingAtNs)
        renderPendingProjectionIfDue()
    }

    private fun renderPendingProjectionIfDue() {
        if (projectionRetired || texture == null || failed || !projectionPending) return
        val handler = worker ?: return
        val now = System.nanoTime()
        val interactive = touchFramePriority.isPending(projectionPendingAtNs, now)
        val waitNs = if (interactive) 0L else projectionCadence?.waitNs(now) ?: 0L
        if (waitNs > 0) {
            if (!handler.hasCallbacks(drawPendingProjection)) {
                handler.postDelayed(drawPendingProjection, (waitNs + 999_999L) / 1_000_000L)
            }
            return
        }
        renderProjection(overlayChanged = false, interactive = interactive)
    }

    private fun renderProjection(overlayChanged: Boolean, interactive: Boolean = false,
                                 refreshRun: MapProjectionStatistics.Run? = null, dispatched: (() -> Unit)? = null) {
        if (projectionRetired || texture == null || failed) return
        val newFrame = projectionPending
        val hadFrame = hasFrame
        val previousTimestamp = projectionTimestampNs
        try {
            val origin = requestedOrigin
            overlayBounds[0] = origin.first.toFloat()
            overlayBounds[1] = th - origin.second - overlayBounds[3]
            val now = System.nanoTime()
            val run = projectionStatistics?.runForFrame(now, refreshRun)
            if (refreshRun != null && run == null) return
            worker?.removeCallbacks(drawPendingProjection)
            projectionPending = false
            if (!draw(now, newFrame, allowUnchangedMap = overlayChanged, projectionRun = run)) return
            dispatched?.invoke()
            projectionCadence?.presented(now, immediate = overlayChanged || interactive)
            if (newFrame && (!hadFrame || projectionTimestampNs <= 0L || projectionTimestampNs != previousTimestamp)) {
                touchFramePriority.onPresented(projectionTimestampNs, projectionPendingAtNs, now)
                val presentedAt = android.os.SystemClock.uptimeMillis()
                if (firstProjectionFrameAtMs == 0L) firstProjectionFrameAtMs = presentedAt
                lastProjectionFrameAtMs = presentedAt
            }
            if (presentedOverlay != showOverlay || presentedOrigin != origin) {
                presentedOrigin = origin
                presentedOverlay = showOverlay
                onPresented?.invoke(showOverlay, origin.first, origin.second)
            }
        } catch (error: Exception) {
            failed = true
            projectionFailure?.invoke(error)
        }
    }

    private fun draw(timeNs: Long, newFrame: Boolean, content: TranscodeRect? = null,
                     sourceWidth: Int = sw, sourceHeight: Int = sh, allowUnchangedMap: Boolean = true,
                     canvasFrame: Boolean = false, encode: Boolean = true,
                     projectionRun: MapProjectionStatistics.Run? = null, probe: ClusterPixelProbe.Sample? = null): Boolean {
        current()
        try {
            if (newFrame) {
                val tex = checkNotNull(texture)
                tex.updateTexImage()
                if (canvasFrame) {
                    if (!canvasFrames.consume(tex.timestamp)) return false
                    if (!encode) return true
                }
                if (projectionFailure != null) {
                    val timestamp = tex.timestamp
                    if (hasFrame && timestamp > 0L && timestamp == projectionTimestampNs) {
                        clusterSource.confirmPending(timestamp, projectionPendingAtNs, projectionPendingEpoch)
                        if (!allowUnchangedMap) return false
                    } else {
                        projectionTimestampNs = timestamp
                        clusterSource.latched(timestamp, projectionPendingAtNs, projectionPendingEpoch)
                    }
                }
                tex.getTransformMatrix(matrix)
                hasFrame = true
                synchronized(frameSignal) {
                    latestMapFrameSeq++
                    frameSignal.notifyAll()
                }
            }
            GLES20.glViewport(0,0,tw,th);GLES20.glClearColor(0f,0f,0f,1f);GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
            if (content != null) {
                // Display coordinates are top-left based; GL viewport placement is bottom-left based.
                GLES20.glViewport(content.x, th - content.y - content.height, content.width, content.height)
            }
            val scale=maxOf((content?.width ?: tw).toDouble()/sourceWidth,(content?.height ?: th).toDouble()/sourceHeight)
            GLES20.glUseProgram(program)
            val pos=GLES20.glGetAttribLocation(program,"p");val uv=GLES20.glGetAttribLocation(program,"uv")
            vertices.position(0);GLES20.glVertexAttribPointer(pos,2,GLES20.GL_FLOAT,false,16,vertices);GLES20.glEnableVertexAttribArray(pos)
            vertices.position(2);GLES20.glVertexAttribPointer(uv,2,GLES20.GL_FLOAT,false,16,vertices);GLES20.glEnableVertexAttribArray(uv)
            GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(program,"m"),1,false,matrix,0)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0);GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,textureId)
            GLES20.glUniform1i(GLES20.glGetUniformLocation(program,"image"),0)
            GLES20.glUniform2f(GLES20.glGetUniformLocation(program,"stepSize"),1f/sourceWidth,1f/sourceHeight)
            GLES20.glUniform1f(GLES20.glGetUniformLocation(program,"sharp"),if(scale>1.001) .18f else 0f)
            if (projectionFailure != null) {
                GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, overlayId)
                GLES20.glUniform1f(GLES20.glGetUniformLocation(program, "mapBrightness"), if (mapNight) .75f else 1f)
                GLES20.glUniform1i(GLES20.glGetUniformLocation(program, "toolbar"), 1)
                GLES20.glUniform1i(GLES20.glGetUniformLocation(program, "showToolbar"), if (showOverlay) 1 else 0)
                GLES20.glUniform4fv(GLES20.glGetUniformLocation(program, "bounds"), 1, overlayBounds, 0)
            }
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP,0,4)
            check(GLES20.glGetError()==GLES20.GL_NO_ERROR){"Codec GPU draw failed"}
            probe?.readBeforeSwap(th)
            check(EGLExt.eglPresentationTimeANDROID(display,window,timeNs))
            // Measure draw preparation and the possibly blocking encoder-surface swap separately.
            // MediaCodec can report the output before eglSwapBuffers returns to the producer.
            if (projectionRun != null) projectionStatistics?.submissionStarted(projectionRun, timeNs)
            val submitAtNs = if (projectionRun != null) System.nanoTime() else 0L
            check(EGL14.eglSwapBuffers(display,window)){"Codec EGL swap failed"}
            if (projectionRun != null) projectionStatistics?.submitted(projectionRun, timeNs, submitAtNs, System.nanoTime())
            return true
        } finally {detach()}
    }
    /** Monotonic frame sequence incremented on each new map OES texture latch. */
    fun mapFrameSeq(): Long = latestMapFrameSeq

    /** Wait up to maxWaitMs for a newer map frame without holding the EGL/bridge monitor. */
    fun awaitNextMapFrame(lastSeq: Long, maxWaitMs: Long) {
        if (maxWaitMs <= 0L || latestMapFrameSeq != lastSeq || projectionRetired || failed) return
        val deadline = SystemClock.uptimeMillis() + maxWaitMs
        synchronized(frameSignal) {
            while (latestMapFrameSeq == lastSeq && clusterSource.ready && !projectionRetired && !failed) {
                val remaining = deadline - SystemClock.uptimeMillis()
                if (remaining <= 0L) break
                try {
                    frameSignal.wait(remaining)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
            }
        }
    }

    @Synchronized fun retireClusterSource() {
        clusterSource.retire(System.nanoTime())
        // updateTexImage latches the latest buffer, not necessarily the one which scheduled
        // this draw. Leave the next attachment's first buffer for its own callback.
        projectionPending = false
        worker?.removeCallbacks(drawPendingProjection)
        synchronized(frameSignal) { frameSignal.notifyAll() }
    }

    // The old listener still delivers already queued events to the main projection.
    // A callback's epoch is captured when installing its listener, never at dispatch.
    @Synchronized fun beginMapAttachment() {
        val tex = texture ?: return
        val handler = worker ?: return
        if (projectionFailure == null || projectionRetired || failed) return
        // A one-frame B can replace a queued A without a second FrameAvailable.
        // Latch A first, leaving its main draw and sequence bookkeeping to the
        // queued callback. No swap, readback or redraw is needed here.
        val previous = try {
            current()
            try {
                tex.updateTexImage()
                tex.getTransformMatrix(matrix)
                tex.timestamp
            } finally { detach() }
        } catch (_: RuntimeException) {
            // An unavailable context must not prevent the main display handoff.
            requireAttachedMapFrame()
            return
        }
        val epoch = clusterSource.beginAttachment(System.nanoTime(), previous)
        tex.setOnFrameAvailableListener({ onProjectionFrameAvailable(epoch) }, handler)
        synchronized(frameSignal) { frameSignal.notifyAll() }
    }

    // Baidu can reuse the same producer through a display, engine or grant handoff.
    // Invalidate only the cluster read, never cancel a pending main-screen draw.
    @Synchronized fun requireAttachedMapFrame() {
        clusterSource.retire(System.nanoTime(), requireTimestamp = true)
        synchronized(frameSignal) { frameSignal.notifyAll() }
    }

    /** True when this bridge owns a live map OES texture that can be sampled for cluster output. */
    @Synchronized fun hasLiveMapFrame(frameFloorNs: Long = Long.MIN_VALUE): Boolean =
        !projectionRetired && !failed && hasFrame && clusterSource.readySince(frameFloorNs) && texture != null &&
            display != EGL14.EGL_NO_DISPLAY && context != EGL14.EGL_NO_CONTEXT && textureId != 0

    // A texture belongs to the map GL context, but its contents belong to one instrument encoder.
    private class ClusterTexture(private val unit: Int, private val sampler: String, private val rect: String) {
        private val cache = ClusterOverlayCache()
        private var id = 0
        private var width = 0
        private var height = 0

        fun bind(program: Int, layer: ClusterOverlay?, targetHeight: Int, stats: ClusterMapPerformance): Boolean {
            GLES20.glUniform1i(GLES20.glGetUniformLocation(program, sampler), unit)
            val location = GLES20.glGetUniformLocation(program, rect)
            if (layer == null) {
                cache.reset()
                GLES20.glUniform4f(location, 0f, 0f, 0f, 0f)
                return true
            }
            val box = layer.bounds
            GLES20.glUniform4f(location, box.x.toFloat(), (targetHeight - box.y).toFloat(),
                box.width.toFloat(), box.height.toFloat())
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0 + unit)
            if (id == 0) {
                val ids = IntArray(1)
                GLES20.glGenTextures(1, ids, 0)
                id = ids[0]
                if (id == 0) return false
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, id)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            } else GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, id)
            val bitmap = layer.bitmap
            if (!cache.needsUpload(bitmap, layer.revision)) return true
            if (bitmap.width == width && bitmap.height == height) {
                GLUtils.texSubImage2D(GLES20.GL_TEXTURE_2D, 0, 0, 0, bitmap)
            } else {
                GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bitmap, 0)
            }
            if (GLES20.glGetError() != GLES20.GL_NO_ERROR) {
                width = 0
                cache.reset()
                return false
            }
            width = bitmap.width
            height = bitmap.height
            cache.uploaded(bitmap, layer.revision)
            stats.uploaded(width.toLong() * height * 4)
            return true
        }

        fun reset() = cache.reset()

        fun delete() {
            if (id != 0) GLES20.glDeleteTextures(1, intArrayOf(id), 0)
            id = 0
            width = 0
            cache.reset()
        }
    }

    /** Sample the original OES map and two independent local overlays in one draw. */
    @Synchronized fun renderClusterFrame(
        output: Surface,
        ptsUs: Long,
        targetWidth: Int,
        targetHeight: Int,
        viewX: Int,
        viewY: Int,
        viewW: Int,
        viewH: Int,
        cropU0: Float,
        cropV0: Float,
        cropU1: Float,
        cropV1: Float,
        banner: ClusterOverlay?,
        compass: ClusterOverlay?,
        performance: ClusterMapPerformance,
        clusterMapNight: Boolean,
        frameFloorNs: Long = Long.MIN_VALUE,
        probe: ClusterPixelProbe.Sample? = null,
    ): Boolean {
        if (!hasLiveMapFrame(frameFloorNs) || !output.isValid) return false
        val config = eglConfig ?: return false
        if (clusterSurfaceRef !== output || clusterWindow == EGL14.EGL_NO_SURFACE) {
            if (clusterWindow != EGL14.EGL_NO_SURFACE) {
                EGL14.eglDestroySurface(display, clusterWindow)
                clusterWindow = EGL14.EGL_NO_SURFACE
            }
            clusterBanner.reset()
            clusterCompass.reset()
            clusterSurfaceRef = output
            clusterWindow = EGL14.eglCreateWindowSurface(display, config, output, intArrayOf(EGL14.EGL_NONE), 0)
            if (clusterWindow == EGL14.EGL_NO_SURFACE) {
                clusterSurfaceRef = null
                return false
            }
        }
        if (!EGL14.eglMakeCurrent(display, clusterWindow, clusterWindow, context)) {
            return false
        }
        try {
            if (clusterProgram == 0) {
                fun compile(kind: Int, source: String): Int {
                    val id = GLES20.glCreateShader(kind)
                    try {
                        GLES20.glShaderSource(id, source)
                        GLES20.glCompileShader(id)
                        val status = IntArray(1)
                        GLES20.glGetShaderiv(id, GLES20.GL_COMPILE_STATUS, status, 0)
                        check(status[0] != 0) { GLES20.glGetShaderInfoLog(id) }
                        return id
                    } catch (e: Exception) {
                        GLES20.glDeleteShader(id)
                        throw e
                    }
                }
                val vs = compile(
                    GLES20.GL_VERTEX_SHADER,
                    "attribute vec4 p; attribute vec2 uv; uniform mat4 m; varying vec2 t; " +
                        "void main(){ gl_Position=p; t=(m*vec4(uv,0.,1.)).xy; }"
                )
                val fs = try {
                    compile(
                        GLES20.GL_FRAGMENT_SHADER,
                        """
                        #extension GL_OES_EGL_image_external : require
                        precision highp float;
                        uniform samplerExternalOES image;
                        uniform sampler2D banner;
                        uniform sampler2D compass;
                        uniform vec4 bannerRect;
                        uniform vec4 compassRect;
                        uniform float mapBrightness;
                        varying vec2 t;
                        vec3 blendTile(vec3 base, sampler2D tile, vec4 bounds) {
                            vec2 d = (gl_FragCoord.xy - bounds.xy) * vec2(1., -1.);
                            if (d.x < 0. || d.y < 0. || d.x >= bounds.z || d.y >= bounds.w) return base;
                            vec4 pixel = texture2D(tile, d / bounds.zw);
                            return pixel.rgb + base * (1. - pixel.a);
                        }
                        void main() {
                            vec3 map = texture2D(image, t).rgb * mapBrightness;
                            map = blendTile(map, banner, bannerRect);
                            gl_FragColor = vec4(blendTile(map, compass, compassRect), 1.0);
                        }
                        """.trimIndent()
                    )
                } catch (e: Exception) {
                    GLES20.glDeleteShader(vs)
                    throw e
                }
                val prog = GLES20.glCreateProgram()
                GLES20.glAttachShader(prog, vs)
                GLES20.glAttachShader(prog, fs)
                GLES20.glLinkProgram(prog)
                GLES20.glDeleteShader(vs)
                GLES20.glDeleteShader(fs)
                val status = IntArray(1)
                GLES20.glGetProgramiv(prog, GLES20.GL_LINK_STATUS, status, 0)
                if (status[0] == 0) {
                    GLES20.glDeleteProgram(prog)
                    return false
                }
                clusterProgram = prog
            }
            GLES20.glViewport(0, 0, targetWidth, targetHeight)
            GLES20.glClearColor(0f, 0f, 0f, 1f)
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
            // GL viewport origin is bottom-left; viewY is top-left based.
            GLES20.glViewport(viewX, targetHeight - viewY - viewH, viewW, viewH)
            // Note: SurfaceTexture UV has v=0 at bottom, v=1 at top.
            // cropV0/cropV1 are passed in top-down normalized coordinates [0..1] (0=top, 1=bottom),
            // so convert to OpenGL bottom-up: vBottom = 1 - cropV1, vTop = 1 - cropV0.
            val vBottom = 1f - cropV1
            val vTop = 1f - cropV0
            clusterVertices.clear()
            clusterVertices.put(floatArrayOf(
                -1f, -1f, cropU0, vBottom,
                 1f, -1f, cropU1, vBottom,
                -1f,  1f, cropU0, vTop,
                 1f,  1f, cropU1, vTop,
            ))
            clusterVertices.position(0)
            GLES20.glUseProgram(clusterProgram)
            val brightness = GLES20.glGetUniformLocation(clusterProgram, "mapBrightness")
            val pos = GLES20.glGetAttribLocation(clusterProgram, "p")
            val uv = GLES20.glGetAttribLocation(clusterProgram, "uv")
            GLES20.glVertexAttribPointer(pos, 2, GLES20.GL_FLOAT, false, 16, clusterVertices)
            GLES20.glEnableVertexAttribArray(pos)
            clusterVertices.position(2)
            GLES20.glVertexAttribPointer(uv, 2, GLES20.GL_FLOAT, false, 16, clusterVertices)
            GLES20.glEnableVertexAttribArray(uv)
            GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(clusterProgram, "m"), 1, false, matrix, 0)
            if (!clusterBanner.bind(clusterProgram, banner, targetHeight, performance) ||
                !clusterCompass.bind(clusterProgram, compass, targetHeight, performance)) return false
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
            GLES20.glUniform1i(GLES20.glGetUniformLocation(clusterProgram, "image"), 0)
            if (probe != null) {
                if (GLES20.glGetError() != GLES20.GL_NO_ERROR) return false
                probe.readGpuSource(targetHeight, brightness)
            }
            GLES20.glUniform1f(brightness, clusterMapBrightness(clusterMapNight))
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            if (GLES20.glGetError() != GLES20.GL_NO_ERROR) return false
            probe?.readBeforeSwap(targetHeight)
            if (!EGLExt.eglPresentationTimeANDROID(display, clusterWindow, ptsUs * 1000L)) return false
            return EGL14.eglSwapBuffers(display, clusterWindow)
        } finally {
            detach()
        }
    }

    @Synchronized fun detachClusterSurface(output: Surface) {
        if (clusterSurfaceRef !== output) return
        if (display != EGL14.EGL_NO_DISPLAY && clusterWindow != EGL14.EGL_NO_SURFACE) {
            EGL14.eglDestroySurface(display, clusterWindow)
        }
        clusterWindow = EGL14.EGL_NO_SURFACE
        clusterSurfaceRef = null
        clusterBanner.reset()
        clusterCompass.reset()
    }

    /** Stop drawing before the map display is rebound, while leaving its surface valid. */
    @Synchronized fun retireProjection() {
        if (projectionFailure == null || projectionRetired) return
        projectionRetired = true
        projectionPending = false
        touchFramePriority.clear()
        worker?.removeCallbacksAndMessages(null)
        onPresented = null
        synchronized(frameSignal) { frameSignal.notifyAll() }
    }

    @Synchronized override fun close() {
        retireProjection()
        synchronized(frameSignal) { frameSignal.notifyAll() }
        worker = null
        decoderSurface?.release();decoderSurface=null
        texture?.release();texture=null
        thread?.quitSafely();thread=null
        if(display!=EGL14.EGL_NO_DISPLAY){
            if(context!=EGL14.EGL_NO_CONTEXT && window!=EGL14.EGL_NO_SURFACE && EGL14.eglMakeCurrent(display,window,window,context)){
                clusterBanner.delete()
                clusterCompass.delete()
                if (clusterProgram != 0) GLES20.glDeleteProgram(clusterProgram)
                if (overlayId != 0) GLES20.glDeleteTextures(1, intArrayOf(overlayId), 0)
                if(program!=0)GLES20.glDeleteProgram(program)
                if(textureId!=0)GLES20.glDeleteTextures(1,intArrayOf(textureId),0)
            }
            detach()
            if(clusterWindow!=EGL14.EGL_NO_SURFACE)EGL14.eglDestroySurface(display,clusterWindow)
            if(window!=EGL14.EGL_NO_SURFACE)EGL14.eglDestroySurface(display,window)
            if(context!=EGL14.EGL_NO_CONTEXT)EGL14.eglDestroyContext(display,context)
            // Default EGLDisplay is process-shared: do not eglTerminate other active UI encoders.
            EGL14.eglReleaseThread()
        }
        clusterWindow=EGL14.EGL_NO_SURFACE;clusterSurfaceRef=null;clusterProgram=0
        eglConfig=null
        window=EGL14.EGL_NO_SURFACE;context=EGL14.EGL_NO_CONTEXT;display=EGL14.EGL_NO_DISPLAY
    }

}

internal class CanvasFrameLatch {
    var pending = false
        private set
    private var timestamp = 0L

    fun posted() {
        check(!pending)
        pending = true
    }

    fun consume(latchedTimestamp: Long): Boolean {
        if (!pending || latchedTimestamp <= timestamp) return false
        timestamp = latchedTimestamp
        pending = false
        return true
    }
}
