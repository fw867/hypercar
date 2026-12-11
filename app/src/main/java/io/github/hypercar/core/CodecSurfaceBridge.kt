package io.github.hypercar.core

import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.opengl.*
import android.os.Handler
import android.os.HandlerThread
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
    private var context = EGL14.EGL_NO_CONTEXT
    private var window = EGL14.EGL_NO_SURFACE
    private var texture: SurfaceTexture? = null
    private var program = 0
    private var textureId = 0
    private var overlayId = 0
    private var overlayBounds = FloatArray(4)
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
    private var projectionTimestampNs = 0L
    private val touchFramePriority = MapTouchFramePriority()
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
                    if (projectionFailure == null) available.offer(true) else onProjectionFrameAvailable()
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
    fun renderFreshCanvas(pts: Long, paint: (android.graphics.Canvas) -> Unit): Boolean {
        if (canvasFrames.pending && !awaitCanvasFrame(pts, encode = false)) return false
        val surface = input
        val canvas = surface.lockCanvas(null)
        try {
            paint(canvas)
        } finally {
            surface.unlockCanvasAndPost(canvas)
            canvasFrames.posted()
        }
        return awaitCanvasFrame(pts, encode = true)
    }

    private fun awaitCanvasFrame(pts: Long, encode: Boolean): Boolean {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(250)
        while (true) {
            val remaining = deadline - System.nanoTime()
            if (remaining <= 0 || available.poll(remaining, TimeUnit.NANOSECONDS) == null) return false
            if (draw(pts * 1000, true, canvasFrame = true, encode = encode)) return true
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
    fun refreshProjectionFrame(run: MapProjectionStatistics.Run) {
        worker?.post {
            synchronized(this) {
                if (hasFrame) renderProjection(overlayChanged = true, refreshRun = run)
            }
        }
    }

    @Synchronized private fun onProjectionFrameAvailable() {
        if (projectionRetired || texture == null || failed) return
        projectionPending = true
        projectionPendingAtNs = System.nanoTime()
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
                                 refreshRun: MapProjectionStatistics.Run? = null) {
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
                     projectionRun: MapProjectionStatistics.Run? = null): Boolean {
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
                    if (!allowUnchangedMap && hasFrame && timestamp > 0L && timestamp == projectionTimestampNs) return false
                    projectionTimestampNs = timestamp
                }
                tex.getTransformMatrix(matrix)
                hasFrame = true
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
    /** Stop drawing before the map display is rebound, while leaving its surface valid. */
    @Synchronized fun retireProjection() {
        if (projectionFailure == null || projectionRetired) return
        projectionRetired = true
        projectionPending = false
        touchFramePriority.clear()
        worker?.removeCallbacksAndMessages(null)
        onPresented = null
    }

    @Synchronized override fun close() {
        retireProjection()
        worker = null
        decoderSurface?.release();decoderSurface=null
        texture?.release();texture=null
        thread?.quitSafely();thread=null
        if(display!=EGL14.EGL_NO_DISPLAY){
            if(context!=EGL14.EGL_NO_CONTEXT && window!=EGL14.EGL_NO_SURFACE && EGL14.eglMakeCurrent(display,window,window,context)){
                if (overlayId != 0) GLES20.glDeleteTextures(1, intArrayOf(overlayId), 0)
                if(program!=0)GLES20.glDeleteProgram(program)
                if(textureId!=0)GLES20.glDeleteTextures(1,intArrayOf(textureId),0)
            }
            detach()
            if(window!=EGL14.EGL_NO_SURFACE)EGL14.eglDestroySurface(display,window)
            if(context!=EGL14.EGL_NO_CONTEXT)EGL14.eglDestroyContext(display,context)
            // Default EGLDisplay is process-shared: do not eglTerminate other active UI encoders.
            EGL14.eglReleaseThread()
        }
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
