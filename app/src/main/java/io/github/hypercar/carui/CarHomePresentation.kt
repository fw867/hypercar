package io.github.hypercar.carui

import android.app.Presentation
import android.content.Context
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.os.Bundle
import android.view.Display
import android.view.Surface
import android.view.ViewGroup
import android.view.WindowManager
import androidx.activity.OnBackPressedDispatcher
import androidx.activity.OnBackPressedDispatcherOwner
import androidx.activity.setViewTreeOnBackPressedDispatcherOwner
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import io.github.hypercar.R

/** App-owned home output. Its lifetime belongs to the projection, independent of the phone UI. */
internal class CarHomePresentation private constructor(context: Context, private val output: VirtualDisplay) :
    Presentation(context, output.display, R.style.Theme_HyperCar), LocalHomeOutput {
    private val owners = Owners()
    private var home: CarHomeWindow? = null
    private var released = false
    @Volatile override var active = false
        private set
    @Volatile override var hasDrawn = false
        private set

    override val displayId: Int get() = display.displayId

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val window = checkNotNull(window)
        setCancelable(false)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED)
        window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        owners.restore(savedInstanceState)
        val mounted = CarHomeWindow(context, window, displayId)
        home = mounted
        val root = mounted.root
        root.setViewTreeLifecycleOwner(owners)
        root.setViewTreeSavedStateRegistryOwner(owners)
        root.setViewTreeViewModelStoreOwner(owners)
        root.setViewTreeOnBackPressedDispatcherOwner(owners)
        root.viewTreeObserver.addOnDrawListener { hasDrawn = true }
        setContentView(root)
        window.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        WindowCompat.getInsetsController(window, root).hide(WindowInsetsCompat.Type.systemBars())
    }

    override fun onStart() {
        super.onStart()
        checkNotNull(home).publish()
        active = true
        owners.lifecycle.currentState = Lifecycle.State.RESUMED
        MusicBridge.refresh()
    }

    override fun onStop() {
        try { super.onStop() } finally { release() }
    }

    override fun dispatchConsoleKey(key: CarConsoleKey) {
        if (!active) return
        if (key == CarConsoleKey.BACK) owners.onBackPressedDispatcher.onBackPressed()
        else home?.dispatchConsoleKey(key)
    }

    override fun close() {
        if (released) return
        try { dismiss() } finally { release() }
    }

    private fun release() {
        if (released) return
        released = true
        active = false
        try {
            home?.close()
            home = null
            owners.destroy()
        } finally { output.release() }
    }

    internal class Owners : SavedStateRegistryOwner, ViewModelStoreOwner, OnBackPressedDispatcherOwner {
        override val lifecycle = LifecycleRegistry(this)
        override val viewModelStore = ViewModelStore()
        override val onBackPressedDispatcher = OnBackPressedDispatcher()
        private val savedState = SavedStateRegistryController.create(this)
        override val savedStateRegistry get() = savedState.savedStateRegistry

        fun restore(state: Bundle?) {
            savedState.performAttach()
            savedState.performRestore(state)
            lifecycle.currentState = Lifecycle.State.CREATED
        }

        fun destroy() {
            if (lifecycle.currentState.isAtLeast(Lifecycle.State.CREATED)) lifecycle.currentState = Lifecycle.State.DESTROYED
            viewModelStore.clear()
        }
    }

    companion object {
        fun open(context: Context, surface: Surface, width: Int, height: Int, dpi: Int): CarHomePresentation {
            val manager = checkNotNull(context.getSystemService(DisplayManager::class.java))
            val output = checkNotNull(manager.createVirtualDisplay("HyperCar Home", width, height, dpi, surface,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION or DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY))
            var presentation: CarHomePresentation? = null
            try {
                check(output.display.flags and Display.FLAG_PRIVATE != 0) { "首页副屏未取得私有标志" }
                presentation = CarHomePresentation(context, output)
                presentation.show()
                check(presentation.active && presentation.isShowing)
                return presentation
            } catch (error: Throwable) {
                runCatching {
                    if (presentation != null) presentation.close() else output.release()
                }.onFailure { if (it !== error) error.addSuppressed(it) }
                throw error
            }
        }
    }
}
