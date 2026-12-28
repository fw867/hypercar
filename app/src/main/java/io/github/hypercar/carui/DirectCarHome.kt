package io.github.hypercar.carui

import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.HardwareRenderer
import android.graphics.RenderNode
import android.hardware.display.DisplayManager
import android.os.Build
import android.view.ContextThemeWrapper
import android.view.Display
import android.view.Surface
import android.view.SurfaceControlViewHost
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.FrameLayout
import android.window.InputTransferToken
import androidx.activity.setViewTreeOnBackPressedDispatcherOwner
import androidx.compose.runtime.Recomposer
import androidx.compose.ui.platform.AndroidUiDispatcher
import androidx.compose.ui.platform.compositionContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import io.github.hypercar.R
import io.github.hypercar.core.MainScreenFirstFrame
import io.github.hypercar.session.HyperCarRepo
import kotlinx.coroutines.launch

internal interface LocalHomeOutput {
    val active: Boolean
    val hasDrawn: Boolean
    val displayId: Int
    fun close()
    fun dispatchConsoleKey(key: CarConsoleKey)
}

internal enum class HomeDrawResult { SUBMITTED, DROPPED, LOST }

internal fun homeDrawResult(flags: Int): HomeDrawResult = when {
    flags and (HardwareRenderer.SYNC_LOST_SURFACE_REWARD_IF_FOUND or
        HardwareRenderer.SYNC_CONTEXT_IS_STOPPED) != 0 -> HomeDrawResult.LOST
    flags and HardwareRenderer.SYNC_FRAME_DROPPED != 0 -> HomeDrawResult.DROPPED
    else -> HomeDrawResult.SUBMITTED
}

/**
 * The windowless host supplies attachment, input and a frame clock for Compose/TextureView.
 * Its surface package is never placed in a phone window. Record the tree once, straight
 * into the encoder, leaving MapPreview's original texture available to the cluster.
 */
internal class DirectCarHome(private val surface: Surface, @Volatile private var display: Display) : LocalHomeOutput, ViewTreeObserver.OnPreDrawListener {
    val clockId: Int? get() = display.takeIf { active && it.isValid }?.displayId
    override val displayId get() = OUTPUT_ID
    @Volatile override var active = false
        private set
    @Volatile override var hasDrawn = false
        private set
    private val owners = CarHomePresentation.Owners()
    private var host: SurfaceControlViewHost? = null
    private var home: CarHomeWindow? = null
    private val scene = RenderNode("HyperCar desktop")
    private val renderer = HardwareRenderer()

    private fun hostContext(app: Context, clock: Display, width: Int, height: Int, dpi: Int): Context {
        require(clock.displayId > 0 && clock.isValid)
        val config = Configuration().apply {
            densityDpi = dpi
            screenWidthDp = width * 160 / dpi
            screenHeightDp = height * 160 / dpi
            orientation = if (width >= height) Configuration.ORIENTATION_LANDSCAPE else Configuration.ORIENTATION_PORTRAIT
        }
        return ContextThemeWrapper(app.createDisplayContext(clock).createConfigurationContext(config), R.style.Theme_HyperCar)
    }

    fun mount(app: Context, width: Int, height: Int, dpi: Int, trace: MainScreenFirstFrame?) {
        val context = hostContext(app, display, width, height, dpi)
        owners.restore(null)
        val window = CarHomeWindow(context, null, OUTPUT_ID)
        home = window
        // A map change replaces the windowless host. Keep the desktop composition
        // and player state owned by this projection, independent of either host.
        val recomposer = Recomposer(AndroidUiDispatcher.Main)
        window.root.compositionContext = recomposer
        owners.lifecycleScope.launch(AndroidUiDispatcher.Main) {
            try { recomposer.runRecomposeAndApplyChanges() } finally { recomposer.cancel() }
        }
        scene.setPosition(0, 0, width, height)
        renderer.setContentRoot(scene)
        trace?.log("direct_surface", "canvas=${width}x$height valid=${surface.isValid}")
        renderer.setSurface(surface)
        trace?.log("direct_host", "clockDisplay=${display.displayId}")
        attachHost(context, window, width, height)
        owners.lifecycle.currentState = Lifecycle.State.RESUMED
        active = true
        window.publish()
        MusicBridge.refresh()
    }

    private fun attachHost(context: Context, window: CarHomeWindow, width: Int, height: Int) {
        check(Build.VERSION.SDK_INT >= 35) { "Direct home requires Android 15" }
        val container = object : FrameLayout(context) {
            // The host has no visible parent. Draw its child only in the encoder pass.
            override fun dispatchDraw(canvas: Canvas) = Unit
        }
        container.setViewTreeLifecycleOwner(owners)
        container.setViewTreeViewModelStoreOwner(owners)
        container.setViewTreeOnBackPressedDispatcherOwner(owners)
        container.setViewTreeSavedStateRegistryOwner(owners)
        container.addView(window.root, FrameLayout.LayoutParams(-1, -1))
        container.viewTreeObserver.addOnPreDrawListener(this)
        // Offscreen: no embedding SurfaceView to supply a token. CarUiCaster routes input.
        val attached = SurfaceControlViewHost(context, display, null as InputTransferToken?)
        host = attached
        attached.setView(container, width, height)
    }

    private fun removeDrawListener(window: CarHomeWindow) {
        val observer = window.root.viewTreeObserver
        if (observer.isAlive) observer.removeOnPreDrawListener(this)
    }

    fun followMap(target: MapPreview.ProjectionDisplay, width: Int, height: Int, dpi: Int) {
        val id = target.id
        val window = home ?: return
        if (!active || CarHomeWindow.current !== window || id <= 0 ||
            display.displayId == id && display.isValid) return
        try {
            check(target.isolated) { "Map display lacks home isolation" }
            val app = window.context.applicationContext
            val clock = checkNotNull(app.getSystemService(DisplayManager::class.java).getDisplay(id))
            val context = hostContext(app, clock, width, height, dpi)
            CarUiCaster.cancelHomeLayoutTouches()
            removeDrawListener(window)
            (window.root.parent as? ViewGroup)?.removeView(window.root)
            host?.release()
            host = null
            display = clock
            attachHost(context, window, width, height)
            window.updateHeartbeat()
            HyperCarRepo.log("CARUI: immersive desktop follows map display=$id")
        } catch (error: RuntimeException) {
            active = false // allow the existing home recovery to use a display-backed desktop
            HyperCarRepo.log("CARUI: cannot follow map display=$id $error")
        }
    }

    // A newly reserved map display is OFF until its first texture is attached.
    // Pre-draw runs after layout even before ViewRootImpl starts drawing.
    override fun onPreDraw(): Boolean {
        drawToEncoder()
        return true
    }

    private fun drawToEncoder() {
        val window = home ?: return
        if (!active || !surface.isValid || CarHomeWindow.current !== window || MapController.mapActive) return
        try {
            val canvas = scene.beginRecording()
            try {
                window.root.draw(canvas)
            } finally {
                scene.endRecording()
            }
            val result = renderer.createRenderRequest().syncAndDraw()
            when (homeDrawResult(result)) {
                HomeDrawResult.LOST -> {
                    active = false
                    HyperCarRepo.log("CARUI: direct home output lost result=$result")
                }
                HomeDrawResult.DROPPED -> Unit
                HomeDrawResult.SUBMITTED -> if (!hasDrawn) hasDrawn = true
            }
        } catch (e: RuntimeException) {
            active = false
            HyperCarRepo.log("CARUI: direct home drawing failed $e")
        }
    }

    override fun dispatchConsoleKey(key: CarConsoleKey) {
        if (!active) return
        if (key == CarConsoleKey.BACK) owners.onBackPressedDispatcher.onBackPressed()
        else home?.dispatchConsoleKey(key)
    }

    override fun close() {
        active = false
        val mounted = home
        home = null
        try {
            try {
                if (mounted != null) removeDrawListener(mounted)
                mounted?.close()
            } finally {
                owners.destroy()
            }
        } finally {
            try { host?.release() } finally {
                host = null
                renderer.destroy()
                scene.discardDisplayList()
            }
        }
    }

    companion object {
        // Never pass this logical output to shell display or input APIs.
        const val OUTPUT_ID = -2
    }
}
