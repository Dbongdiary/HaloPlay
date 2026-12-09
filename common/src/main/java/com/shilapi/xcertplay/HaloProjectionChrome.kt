// SPDX-License-Identifier: GPL-3.0-only
// Original HaloPlay integration: local glass chrome around the existing native projection surface.
package com.shilapi.xcertplay

import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import androidx.core.view.doOnLayout
import org.json.JSONObject

/**
 * Positions the existing native surface/gesture tree under a local, transparent WebView aperture.
 * Neither frames nor touch coordinates travel through JavaScript. The WebView owns only the chrome.
 */
internal class HaloProjectionChrome(
    private val activity: CarPlayHostActivity,
    private val nativeContent: View,
) {
    private val handler = Handler(Looper.getMainLooper())
    private val root = FrameLayout(activity).apply { setBackgroundColor(Color.BLACK) }
    private val web = HaloWebView(activity)
    private val rearCam = HaloRearCamOverlay(activity)
    private val facade = HaloNativeFacade(activity, web::emit)
    private var viewport: Rect? = null
    private var revision = 0
    private var destroyed = false
    private var resumed = false
    private var windowResizePending = false
    private var viewportVisible = false
    private var projectionRequested = true
    private var watchdogDialog: AlertDialog? = null
    private var removeStateObserver: (() -> Unit)? = null
    var viewportReady: Boolean = false
        private set

    val view: View get() = root
    val projectionTouchEnabled: Boolean get() = web.touchAperture != null

    private val viewportWatchdog = Runnable {
        if (!destroyed && resumed && projectionRequested && !viewportReady && !activity.isFinishing && !activity.isDestroyed) {
            watchdogDialog?.dismiss()
            watchdogDialog = AlertDialog.Builder(activity)
                .setTitle("HaloPlay interface")
                .setMessage("The interface has not finished loading. Retry to open the CarPlay frame.")
                .setPositiveButton("Retry") { _, _ ->
                    web.loadUi("carplay")
                    handler.postDelayed(viewportWatchdogTask(), VIEWPORT_TIMEOUT_MILLIS)
                }
                .setNegativeButton("Home") { _, _ -> openHome() }
                .show()
        }
    }

    // Access through a function avoids a self-referential property initializer in the retry listener.
    private fun viewportWatchdogTask(): Runnable = viewportWatchdog

    init {
        // No surface is created at a fictitious full-window size before JS measures the actual frame.
        nativeContent.visibility = View.INVISIBLE
        root.addView(nativeContent, FrameLayout.LayoutParams(1, 1, Gravity.TOP or Gravity.LEFT))
        root.addView(rearCam.view, rearCam.layoutParams())
        root.addView(web, FrameLayout.LayoutParams(-1, -1))
        rearCam.detectUsbCamera()
        root.addOnLayoutChangeListener { _, l, t, r, b, oldLeft, oldTop, oldRight, oldBottom ->
            if (oldRight - oldLeft > 0 && oldBottom - oldTop > 0 &&
                (r - l != oldRight - oldLeft || b - t != oldBottom - oldTop)) {
                windowResizePending = true
            }
        }
        web.onViewport = ::positionViewport
        web.onCommand = { action, payload, reply ->
            when (action) {
                "home.open" -> { openHome(); reply(JSONObject().put("ok", true)) }
                "settings.open" -> { showSettings(); reply(JSONObject().put("ok", true)) }
                "picture.open" -> { showPictureControls(); reply(JSONObject().put("ok", true)) }
                "rearcam.record" -> {
                    rearCam.toggleRecord()
                    reply(JSONObject().put("ok", true).put("result", JSONObject().put("state", facade.getState())))
                }
                "app.close" -> { reply(JSONObject().put("ok", true)); activity.finish() }
                else -> facade.command(action, payload, reply)
            }
        }
        removeStateObserver = HaloSessionState.observe {
            handler.post {
                if (!destroyed) refreshTouchAperture()
            }
        }
        web.loadUi("carplay")
    }

    private fun positionViewport(rect: Rect?) {
        if (destroyed) return
        if (rect == null) {
            // An opaque settings/modal page covers the last surface. Keep it alive behind the page.
            viewportVisible = false
            projectionRequested = false
            handler.removeCallbacks(viewportWatchdog)
            web.touchAperture = null
            activity.haloReleaseTouches()
            return
        }
        if (rect.width() <= 0 || rect.height() <= 0) return
        val changed = viewport != rect
        val firstViewport = !viewportReady
        if (changed) activity.haloReleaseTouches()
        if (changed) viewportReady = false
        viewport = Rect(rect)
        viewportVisible = true
        projectionRequested = true
        refreshTouchAperture()
        handler.removeCallbacks(viewportWatchdog)
        watchdogDialog?.dismiss()
        watchdogDialog = null
        val params = nativeContent.layoutParams as FrameLayout.LayoutParams
        if (changed || params.width != rect.width() || params.height != rect.height()) {
            nativeContent.layoutParams = FrameLayout.LayoutParams(rect.width(), rect.height(), Gravity.TOP or Gravity.LEFT).apply {
                leftMargin = rect.left
                topMargin = rect.top
            }
        }
        nativeContent.visibility = View.VISIBLE
        if (!changed && !firstViewport && !windowResizePending) return
        val currentRevision = ++revision
        nativeContent.doOnLayout {
            if (!destroyed && currentRevision == revision) {
                viewportReady = true
                refreshTouchAperture()
                val realWindowChanged = windowResizePending
                windowResizePending = false
                activity.haloProjectionViewportReady(realWindowChanged)
            }
        }
    }

    private fun refreshTouchAperture() {
        val enabled = viewportVisible && viewportReady && HaloSessionState.snapshot().optBoolean("videoReady", false)
        if (!enabled && web.touchAperture != null) activity.haloReleaseTouches()
        web.touchAperture = viewport?.takeIf { enabled }?.let(::Rect)
    }

    fun onBack() {
        activity.haloReleaseTouches()
        if (web.bridgeReady) web.emit(JSONObject().put("type", "back")) else activity.finish()
    }

    fun onResume() {
        if (destroyed) return
        resumed = true
        facade.onResume()
        dispatchState()
        handler.removeCallbacks(viewportWatchdog)
        if (!viewportReady && projectionRequested) handler.postDelayed(viewportWatchdog, VIEWPORT_TIMEOUT_MILLIS)
    }

    fun onPause() {
        resumed = false
        facade.onPause()
        handler.removeCallbacks(viewportWatchdog)
    }

    fun showSettings() {
        activity.haloReleaseTouches()
        viewportVisible = false
        projectionRequested = false
        web.touchAperture = null
        web.navigate("settings")
    }

    fun showProjection() {
        projectionRequested = true
        web.navigate("carplay")
        handler.removeCallbacks(viewportWatchdog)
        if (!viewportReady && resumed) handler.postDelayed(viewportWatchdog, VIEWPORT_TIMEOUT_MILLIS)
    }

    fun showPictureControls() {
        activity.haloReleaseTouches()
        viewportVisible = false
        projectionRequested = false
        web.touchAperture = null
        web.navigate("picture")
    }

    fun dispatchState() {
        if (!destroyed) web.emit(JSONObject().put("type", "state").put("state", facade.getState()))
    }

    private fun openHome() {
        activity.haloReleaseTouches()
        activity.startActivity(Intent(activity, HaloPlayActivity::class.java)
            .putExtra("page", "home").addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
    }

    fun onDestroy() {
        if (destroyed) return
        destroyed = true
        ++revision
        handler.removeCallbacksAndMessages(null)
        watchdogDialog?.dismiss()
        watchdogDialog = null
        removeStateObserver?.invoke()
        removeStateObserver = null
        facade.onDestroy()
        rearCam.onDestroy()
        web.closeBridge()
        root.removeView(web)
        web.destroy()
    }

    private companion object { const val VIEWPORT_TIMEOUT_MILLIS = 8_000L }
}
