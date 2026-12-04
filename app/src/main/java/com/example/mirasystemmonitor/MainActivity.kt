package com.example.mirasystemmonitor

import android.app.Activity
import android.os.Bundle
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.Window
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class MainActivity : Activity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var dial: MonitorDialView
    private val client = MonitorClient()
    private var pollingJob: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestWindowFeature(Window.FEATURE_NO_TITLE)
        window.setFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN, WindowManager.LayoutParams.FLAG_FULLSCREEN)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        applyImmersiveMode()
        dial = MonitorDialView(this)
        // The immutable plate sits in its own view: only the dial layer is invalidated
        // every frame, so the background bitmap is composited once.
        val root = FrameLayout(this)
        val plate = ImageView(this)
        plate.scaleType = ImageView.ScaleType.CENTER_CROP
        root.addView(plate, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        root.addView(dial, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        setContentView(root)
        root.viewTreeObserver.addOnGlobalLayoutListener(object : ViewTreeObserver.OnGlobalLayoutListener {
            override fun onGlobalLayout() {
                if (root.width <= 0 || root.height <= 0) return
                plate.setImageBitmap(dial.buildStaticBitmap(root.width, root.height))
                root.viewTreeObserver.removeOnGlobalLayoutListener(this)
            }
        })
    }

    private fun applyImmersiveMode() {
        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_FULLSCREEN or
                View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE
            )
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        // Android 5.1 drops the immersive flags after dialogs or focus loss.
        if (hasFocus) applyImmersiveMode()
    }

    override fun onResume() {
        super.onResume()
        if (pollingJob?.isActive == true) return
        pollingJob = scope.launch {
            while (isActive) {
                val startedAt = SystemClock.elapsedRealtime()
                dial.setSnapshot(client.discoverAndRead())
                // Fixed cadence: subtract the request time so samples stay 1s apart.
                val elapsed = SystemClock.elapsedRealtime() - startedAt
                delay((SAMPLE_INTERVAL_MS - elapsed).coerceAtLeast(100L))
            }
        }
    }

    override fun onPause() {
        pollingJob?.cancel()
        pollingJob = null
        super.onPause()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private companion object {
        const val SAMPLE_INTERVAL_MS = 1_000L
    }
}
