package com.shilapi.xcertplay

import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import org.json.JSONObject

/** The installed APK's offline interface; the CarPlay transport and decoder remain native. */
class HaloPlayActivity : ComponentActivity() {
    private lateinit var ui: HaloWebView
    private lateinit var facade: HaloNativeFacade
    private var removeObserver: (() -> Unit)? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.rgb(12, 29, 41)))
        if (android.os.Build.VERSION.SDK_INT >= 28) window.attributes = window.attributes.apply {
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        WindowInsetsControllerCompat(window, window.decorView).apply {
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(WindowInsetsCompat.Type.systemBars())
        }
        ui = HaloWebView(this)
        facade = HaloNativeFacade(this) { ui.emit(it) }
        ui.onCommand = { action, payload, reply ->
            when (action) {
                "app.close" -> { reply(ok()); finish() }
                "home.open" -> { ui.navigate("home"); reply(ok()) }
                "settings.open" -> { ui.navigate("settings"); reply(ok()) }
                else -> facade.command(action, payload, reply)
            }
        }
        setContentView(ui)
        removeObserver = HaloSessionState.observe { ui.emit(JSONObject().put("type", "state").put("state", facade.getState())) }
        ui.loadUi(intent.getStringExtra("page") ?: "home")
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (ui.bridgeReady) ui.emit(JSONObject().put("type", "back")) else finish()
            }
        })
        consumeTrustedAutoConnect(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent); setIntent(intent)
        ui.navigate(intent.getStringExtra("page") ?: "home")
        consumeTrustedAutoConnect(intent)
    }

    private fun consumeTrustedAutoConnect(intent: Intent) {
        val trustedBt = intent.getStringExtra(PhoneBluetoothReceiver.EXTRA_AUTO_CONNECT) == PhoneBluetoothReceiver.launchToken
        intent.removeExtra(PhoneBluetoothReceiver.EXTRA_AUTO_CONNECT)
        val trustedIgnition = intent.getStringExtra(PowerIgnitionReceiver.EXTRA_IGNITION_CONNECT) == PowerIgnitionReceiver.launchToken
        intent.removeExtra(PowerIgnitionReceiver.EXTRA_IGNITION_CONNECT)
        if (trustedBt && DiPlayPreferences.connectOnPhoneBluetooth(this) && DiPlayPreferences.phoneAddress(this) != null) {
            ui.post { facade.command("connect", JSONObject().put("transport", "wireless"), {}) }
            return
        }
        if (trustedIgnition) {
            val wireless = DiPlayPreferences.autoConnectWireless(this)
            if (!wireless || DiPlayPreferences.phoneAddress(this) != null) {
                ui.post { facade.command("connect", JSONObject().put("transport", if (wireless) "wireless" else "usb"), {}) }
            }
        }
    }

    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
        if (BikerKeyMapper.handleKeyEvent(this, event, CarPlayBackgroundSession.snapshot()?.controller)) return true
        return super.dispatchKeyEvent(event)
    }

    override fun onResume() { super.onResume(); if (::facade.isInitialized) facade.onResume() }
    override fun onPause() { if (::facade.isInitialized) facade.onPause(); super.onPause() }
    override fun onDestroy() {
        removeObserver?.invoke()
        if (::facade.isInitialized) facade.onDestroy()
        if (::ui.isInitialized) { ui.closeBridge(); ui.destroy() }
        super.onDestroy()
    }

    private fun ok() = JSONObject().put("ok", true).put("result", JSONObject())
}
