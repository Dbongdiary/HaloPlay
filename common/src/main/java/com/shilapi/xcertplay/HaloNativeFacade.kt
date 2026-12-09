/* SPDX-License-Identifier: AGPL-3.0-or-later
 * HaloPlay local interface, built on the DiPlay and xcertplay receiver.
 */
package com.shilapi.xcertplay

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Base64
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import com.shilapi.xcertplay.airplay.SafeAreaRect
import com.shilapi.xcertplay.orchestration.ManualHotspotValidation
import com.shilapi.xcertplay.orchestration.MfiTarget
import com.shilapi.xcertplay.orchestration.WirelessHotspotMode
import com.shilapi.xcertplay.setup.SetupGuide
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID

/**
 * Typed, local-only capability boundary for the packaged HaloPlay interface.
 * It never exposes preference dictionaries, credentials, files, arbitrary intents or controller
 * listeners. The projection host keeps sole ownership of its media and touch callbacks.
 * Construct before STARTED, because Android permission launchers are registered here.
 */
internal class HaloNativeFacade(
    private val activity: ComponentActivity,
    private val emit: (JSONObject) -> Unit,
) {
    private val main = Handler(Looper.getMainLooper())
    private val ui = activity.getSharedPreferences("haloplay_ui", Context.MODE_PRIVATE)
    private val phoneTokens = linkedMapOf<String, String>()
    private var resumed = false
    private var destroyed = false
    private var lastPublished = ""
    private var autoConnectConsidered = false
    private var connectionLaunchInFlight = false
    private var permissionCompletion: ((Boolean) -> Unit)? = null
    private var permissionKind: String? = null
    private var wallpaperCompletion: ((JSONObject) -> Unit)? = null
    private var cachedWallpaperStamp: Long = -1L
    private var cachedWallpaperDataUrl: String? = null
    private var removeSessionObserver: (() -> Unit)? = null
    private var removeBikerObserver: (() -> Unit)? = null
    private var removeRearCamObserver: (() -> Unit)? = null
    private var removePackRadarObserver: (() -> Unit)? = null
    private var removePackIntercomObserver: (() -> Unit)? = null
    private val telemetryMonitor = RideTelemetryMonitor(activity)
    private val packRadar = HaloPackRadarController(activity)
    private val packIntercom = HaloPackIntercomController(activity)
    private val wallpaperPickerLauncher = activity.registerForActivityResult(
        ActivityResultContracts.GetContent(),
    ) { uri ->
        val completion = wallpaperCompletion
        wallpaperCompletion = null
        if (uri == null) {
            completion?.invoke(error("CANCELLED", "No image was selected."))
            return@registerForActivityResult
        }
        val saved = saveCustomWallpaper(uri)
        if (saved) {
            ui.edit().putString("wallpaper", "custom").apply()
            val state = getState()
            completion?.invoke(ok(obj("saved" to true, "state" to state)))
            publish()
        } else {
            completion?.invoke(error("INVALID_IMAGE", "Could not read that image. Choose a JPEG, PNG or WebP photo."))
        }
    }
    private val permissionLauncher = activity.registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) {
        val kind = permissionKind
        val completion = permissionCompletion
        permissionKind = null
        permissionCompletion = null
        completion?.invoke(kind != null && permissionGranted(kind))
        publish()
    }
    private val uiListener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
        main.post { if (!destroyed) { applyWindowPreferences(); publish() } }
    }
    private val poll = object : Runnable {
        override fun run() {
            if (!resumed || destroyed) return
            publish()
            main.postDelayed(this, 1000)
        }
    }

    init {
        ui.registerOnSharedPreferenceChangeListener(uiListener)
        removeSessionObserver = HaloSessionState.observe { if (resumed && !destroyed) publish() }
        removeBikerObserver = HaloBikerState.observe {
            main.post {
                if (resumed && !destroyed) {
                    applyWindowPreferences()
                    publish()
                }
            }
        }
        removeRearCamObserver = HaloRearCamState.observe { main.post { if (resumed && !destroyed) publish() } }
        removePackRadarObserver = HaloPackRadarState.observe { main.post { if (resumed && !destroyed) publish() } }
        removePackIntercomObserver = HaloPackIntercomState.observe { main.post { if (resumed && !destroyed) publish() } }
    }

    fun onResume() {
        resumed = true
        if (permissionCompletion == null) connectionLaunchInFlight = false
        telemetryMonitor.start()
        packRadar.sync()
        packIntercom.sync()
        applyWindowPreferences()
        main.removeCallbacks(poll)
        main.post(poll)
        // Opening Settings or returning from Android permissions must not restart a session.
        if (!autoConnectConsidered && activity is HaloPlayActivity &&
            activity.intent.getStringExtra("page").let { it == null || it == "home" }) {
            autoConnectConsidered = true
            if (DiPlayPreferences.autoConnect(activity) && SetupGuide.seen(activity) &&
                !CarPlayBackgroundSession.hasSession()) {
                val wireless = DiPlayPreferences.autoConnectWireless(activity)
                if (!wireless || DiPlayPreferences.phoneAddress(activity) != null) {
                    main.post { if (resumed && !destroyed) connect(wireless, false) { publish() } }
                }
            }
        }
    }

    fun onPause() {
        resumed = false
        telemetryMonitor.stop()
        packRadar.stop()
        packIntercom.stop()
        main.removeCallbacks(poll)
        CarPlayPicture.showOriginal(false)
    }

    fun onDestroy() {
        destroyed = true
        resumed = false
        telemetryMonitor.stop()
        packRadar.stop()
        packIntercom.stop()
        main.removeCallbacksAndMessages(null)
        ui.unregisterOnSharedPreferenceChangeListener(uiListener)
        removeSessionObserver?.invoke()
        removeSessionObserver = null
        removeBikerObserver?.invoke()
        removeBikerObserver = null
        removeRearCamObserver?.invoke()
        removeRearCamObserver = null
        removePackRadarObserver?.invoke()
        removePackRadarObserver = null
        removePackIntercomObserver?.invoke()
        removePackIntercomObserver = null
        permissionCompletion = null
        wallpaperCompletion = null
        permissionLauncher.unregister()
        wallpaperPickerLauncher.unregister()
        CarPlayPicture.showOriginal(false)
    }

    /** Only call from Android's main thread. Safe for the secure WebMessage dispatcher. */
    @SuppressLint("MissingPermission") // Bonded devices are obtained only after the explicit runtime check.
    fun command(action: String, payload: JSONObject, reply: (JSONObject) -> Unit) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { command(action, payload, reply) }
            return
        }
        if (destroyed) { reply(error("CLOSED", "This screen has closed.")); return }
        val once = once(reply)
        try {
            when (action) {
                "getState" -> once(ok(getState()))
                "listPhones" -> once(ok(obj("phones" to phones())))
                "selectPhone" -> {
                    val token = text(payload, "id", 80)
                    val address = phoneTokens[token] ?: fail("PHONE_UNAVAILABLE", "Refresh the paired iPhone list and choose again.")
                    val device = bondedDevices().firstOrNull { it.address == address }
                        ?: fail("PHONE_UNAVAILABLE", "That phone is no longer paired. Open Bluetooth settings to pair it.")
                    DiPlayPreferences.savePhone(activity, device.address, device.name ?: "iPhone")
                    markReconnect()
                    changed(once)
                }
                "connect" -> {
                    val transport = text(payload, "transport", 20)
                    require(transport == "wireless" || transport == "usb")
                    connect(transport == "wireless", false, once)
                }
                "openProjection" -> {
                    if (!CarPlayBackgroundSession.hasSession()) fail("NO_SESSION", "Connect your iPhone first.")
                    openProjection(once)
                }
                "disconnect" -> CarPlayBackgroundSession.stop {
                    main.post { if (!destroyed) { PendingReconnect.clear(); changed(once) } }
                }
                "reconnect" -> connect(AirPlayPersistence.loadWirelessEnabled(activity), true, once)
                "requestPermission" -> {
                    val kind = text(payload, "permission", 30)
                    requestPermission(kind) { granted ->
                        once(if (granted) ok(obj("granted" to true, "state" to getState()))
                        else error("PERMISSION_DENIED", "Permission was not granted. You can change it in Android app settings."))
                    }
                }
                "openSystemSettings" -> {
                    openSystemSettings(text(payload, "page", 30))
                    once(ok(obj("opened" to true)))
                }
                "setSetting" -> setSetting(text(payload, "key", 60), payload.get("value"), once)
                "saveNetwork" -> { saveNetwork(payload); changed(once) }
                "completeSetup" -> { SetupGuide.markSeen(activity); changed(once) }
                "siri" -> {
                    if (!CarPlayBackgroundSession.active) fail("NO_SESSION", "Connect your iPhone before using Siri.")
                    if (!permissionGranted("microphone")) fail("MICROPHONE_REQUIRED", "Allow microphone access to speak to Siri.")
                    val sent = CarPlayBackgroundSession.snapshot()?.controller?.requestSiri() == true
                    if (!sent) fail("SIRI_UNAVAILABLE", "The iPhone is not ready for a Siri request yet.")
                    once(ok(obj("requested" to true)))
                }
                "picture.set" -> {
                    val key = text(payload, "key", 30)
                    require(key in CarPlayPicture.keys)
                    val value = integer(payload.get("value"))
                    require(value in CarPlayPicture.range(key))
                    CarPlayPicture.preferences(activity).edit().putInt(key, value).apply()
                    changed(once)
                }
                "picture.reset" -> { CarPlayPicture.reset(CarPlayPicture.preferences(activity)); changed(once) }
                "picture.original" -> {
                    val enabled = boolean(payload.get("enabled"))
                    if (enabled && !pictureAvailable()) fail("PICTURE_UNAVAILABLE", "Picture comparison requires an active texture video surface.")
                    CarPlayPicture.showOriginal(enabled)
                    once(ok(obj("enabled" to enabled)))
                }
                "safeArea.set" -> { saveSafeArea(payload); changed(once) }
                "safeArea.reset" -> {
                    val display = CarPlayBackgroundSession.snapshot()?.display
                        ?: fail("NO_DISPLAY", "Connect once before adjusting the CarPlay safe area.")
                    AirPlayPersistence.clearSafeAreaRect(activity, display.windowWidth, display.windowHeight)
                    markReconnect(); changed(once)
                }
                "wallpaper.pick" -> {
                    if (wallpaperCompletion != null) fail("PICKER_OPEN", "Finish choosing an image first.")
                    wallpaperCompletion = once
                    try { wallpaperPickerLauncher.launch("image/*") }
                    catch (_: Exception) {
                        wallpaperCompletion = null
                        fail("PICKER_UNAVAILABLE", "No photo picker is available on this Android device.")
                    }
                }
                "wallpaper.clear" -> {
                    clearCustomWallpaper()
                    if (ui.getString("wallpaper", "aurora") == "custom") ui.edit().putString("wallpaper", "aurora").apply()
                    changed(once)
                }
                "biker.rainLock" -> {
                    HaloBikerState.setRainLock(boolean(payload.get("enabled")))
                    changed(once)
                }
                "biker.zeroLean" -> {
                    telemetryMonitor.zeroLeanAngle()
                    changed(once)
                }
                "biker.setEmergencyContact" -> {
                    val phone = text(payload, "phone", 24).trim()
                    if (phone.isNotEmpty() && !phone.matches(Regex("[+0-9()\\s-]{3,24}"))) {
                        fail("INVALID_PHONE", "Enter a valid phone number or leave it blank to clear.")
                    }
                    ui.edit().putString("emergencyContact", phone).apply()
                    changed(once)
                }
                "biker.crashTest" -> {
                    telemetryMonitor.startCrashCountdown(15)
                    changed(once)
                }
                "biker.crashCancel" -> {
                    telemetryMonitor.cancelCrashCountdown()
                    changed(once)
                }
                "biker.crashSendNow" -> {
                    telemetryMonitor.sendCrashAlertNow()
                    changed(once)
                }
                "rearcam.toggle" -> {
                    val want = if (payload.has("visible")) boolean(payload.get("visible")) else !HaloRearCamState.pipVisible
                    val source = ui.getString("rearCamSource", "usb_uvc") ?: "usb_uvc"
                    if (want && source != "wifi_stream" && !permissionGranted("camera")) {
                        requestPermission("camera") { granted ->
                            if (granted) { HaloRearCamState.setPipVisible(true); changed(once) }
                            else once(error("CAMERA_REQUIRED", "Allow camera access to show the Rear-View PiP."))
                        }
                    } else {
                        HaloRearCamState.setPipVisible(want)
                        changed(once)
                    }
                }
                "rearcam.record" -> {
                    HaloRearCamState.setRecording(!HaloRearCamState.recording)
                    changed(once)
                }
                "rearcam.setUrl" -> {
                    val raw = text(payload, "url", 256).trim()
                    if (raw.isNotEmpty() && !HaloRearCamState.isAllowedLocalStreamUrl(raw)) {
                        fail("INVALID_STREAM_URL", "Use a local Wi-Fi camera address (e.g. http://10.5.5.9:8080/... or 192.168.x.x).")
                    }
                    ui.edit().putString("rearCamUrl", raw).apply()
                    changed(once)
                }
                "pack.setCode" -> {
                    val code = text(payload, "code", 12).trim().uppercase()
                    if (!code.matches(Regex("[A-Z0-9_-]{2,12}"))) {
                        fail("INVALID_PACK_CODE", "Use 2–12 letters or numbers for your group ride Pack Code.")
                    }
                    ui.edit().putString("packCode", code).apply()
                    if (ui.getBoolean("packRadarEnabled", false)) { packRadar.stop(); packRadar.sync() }
                    changed(once)
                }
                "pack.ptt" -> {
                    HaloPackIntercomState.setPtt(boolean(payload.get("active")))
                    changed(once)
                }
                "pack.mute" -> {
                    HaloPackIntercomState.setMuted(boolean(payload.get("muted")))
                    changed(once)
                }
                "getDiagnostics" -> once(ok(diagnostics()))
                else -> once(error("UNKNOWN_ACTION", "This action is not available."))
            }
        } catch (e: FacadeFailure) {
            once(error(e.code, e.message ?: "Unable to complete this action."))
        } catch (_: SecurityException) {
            once(error("PERMISSION_REQUIRED", "Android permission is required. Review the permissions on this screen."))
        } catch (_: IllegalArgumentException) {
            once(error("INVALID_VALUE", "Choose a supported value for this control."))
        } catch (_: org.json.JSONException) {
            once(error("INVALID_REQUEST", "This control sent an incomplete request."))
        } catch (_: Exception) {
            // Never forward exception strings: network and setup errors may contain private material.
            once(error("ACTION_FAILED", "Android could not complete this action. Review the connection and permissions, then try again."))
        }
    }

    fun getState(): JSONObject {
        val running = CarPlayBackgroundSession.hasSession()
        val active = CarPlayBackgroundSession.active
        val wireless = AirPlayPersistence.loadWirelessEnabled(activity)
        val settings = JSONObject()
        definitions().forEach { settings.put(it.key, it.read()) }
        val picturePrefs = CarPlayPicture.preferences(activity)
        val picture = obj("available" to pictureAvailable())
        CarPlayPicture.keys.forEach { picture.put(it, CarPlayPicture.value(picturePrefs, it)) }
        val permissions = JSONObject()
        listOf("bluetooth", "microphone", "notifications", "location", "nearbyWifi", "camera", "blePack").forEach {
            permissions.put(it, permissionGranted(it))
        }
        val progress = HaloSessionState.snapshot()
        val phase = progress.optString("phase", "idle")
        val message = when {
            !progress.isNull("lastError") && progress.optString("lastError").isNotBlank() -> progress.optString("lastError")
            active -> "CarPlay session active"
            running || connectionLaunchInFlight -> "Connecting to your iPhone"
            else -> LastConnectionProblem.homeLine(activity) ?: "Ready when you are"
        }
        return obj(
            "app" to obj("name" to "HaloPlay", "version" to appVersion(), "localOnly" to true,
                "darkAppearance" to activity.resolveAppNightNow()),
            "session" to obj("status" to if (active) "active" else if (phase == "error") "error"
                else if (running || connectionLaunchInFlight) "connecting" else "idle",
                "running" to running, "active" to active, "videoReady" to videoReady(),
                "phase" to phase,
                "reconnectRequired" to reconnectRequired(), "transport" to if (wireless) "wireless" else "usb", "message" to message),
            "phone" to obj("selected" to (DiPlayPreferences.phoneAddress(activity) != null),
                "name" to DiPlayPreferences.phoneName(activity)),
            "phones" to phones(), "permissions" to permissions,
            "connection" to obj("transport" to if (wireless) "wireless" else "usb",
                "wirelessMode" to wirelessModeKey(AirPlayPersistence.loadWirelessHotspotMode(activity)),
                "bluetoothEnabled" to bluetoothEnabled(), "wifiEnabled" to wifiEnabled(),
                "manualSsid" to AirPlayPersistence.loadManualHotspotSsid(activity),
                "manualPasswordSet" to AirPlayPersistence.loadManualHotspotPassphrase(activity).isNotEmpty(),
                "existingSsid" to AirPlayPersistence.loadExistingWifiSsid(activity),
                "existingPasswordSet" to AirPlayPersistence.loadExistingWifiPassphrase(activity).isNotEmpty()),
            "settings" to settings, "settingsSchema" to schema(),
            "onboarding" to obj("completed" to SetupGuide.seen(activity)),
            "capabilities" to obj("nativeReceiver" to true, "projectionHost" to (activity is CarPlayHostActivity), "siri" to active),
            "picture" to picture, "safeArea" to safeArea(), "customWallpaper" to customWallpaperState(), "biker" to HaloBikerState.snapshot(activity), "rearCam" to HaloRearCamState.snapshot(activity), "packRadar" to HaloPackRadarState.snapshot(activity), "packIntercom" to HaloPackIntercomState.snapshot(activity), "diagnostics" to diagnostics(),
            "about" to obj("attribution" to "HaloPlay includes DiPlay and xcertplay. Original copyright notices and GPL/AGPL source licenses are preserved.",
                "privacy" to "The interface and receiver run locally. No account, analytics, update check or authentication server. Wi-Fi and Bluetooth are used to connect to your iPhone.",
                "status" to "Personal experimental receiver. Compatibility depends on Android and iOS."),
        )
    }

    private fun connect(wireless: Boolean, confirmed: Boolean, reply: (JSONObject) -> Unit) {
        try {
            if (connectionLaunchInFlight) fail("CONNECTION_STARTING", "The receiver is already starting. Finish any Android prompt first.")
            if (CarPlayBackgroundSession.hasSession() && !confirmed)
                fail("CONFIRM_RECONNECT", "A session is already running. Reconnect to restart it, or open the current session.")
            if (wireless) {
                if (!permissionGranted("bluetooth")) fail("BLUETOOTH_PERMISSION_REQUIRED", "Allow Nearby devices to choose and connect your iPhone.")
                if (!bluetoothEnabled()) fail("BLUETOOTH_OFF", "Turn on Bluetooth and pair your iPhone in Android settings.")
                val selected = DiPlayPreferences.phoneAddress(activity)
                if (selected == null || bondedDevices().none { it.address == selected }) fail("CHOOSE_PHONE", "Choose your paired iPhone first.")
                val mode = AirPlayPersistence.loadWirelessHotspotMode(activity)
                if (mode == WirelessHotspotMode.WIFI_P2P && !wifiEnabled()) fail("WIFI_OFF", "Turn on Wi-Fi before starting wireless CarPlay.")
                if (mode == WirelessHotspotMode.MANUAL && ManualHotspotValidation.error(
                        AirPlayPersistence.loadManualHotspotSsid(activity), AirPlayPersistence.loadManualHotspotPassphrase(activity)) != null)
                    fail("NETWORK_SETUP_REQUIRED", "Save the hotspot name and password, then enable that hotspot in Android settings.")
                if (mode == WirelessHotspotMode.EXISTING_WIFI && ManualHotspotValidation.error(
                        AirPlayPersistence.loadExistingWifiSsid(activity), AirPlayPersistence.loadExistingWifiPassphrase(activity)) != null)
                    fail("NETWORK_SETUP_REQUIRED", "Save the existing Wi-Fi name and password, and connect Android to that network.")
            }
            // The existing native projection host owns transport, USB, microphone, location and VPN prompts.
            // Authentication bootstrap remains inside the local engine; nothing is serialized to the page.
            connectionLaunchInFlight = true
            try { DiPlayBootstrap.ensure(activity, MfiTarget.LOCAL) }
            catch (_: Exception) { fail("RECEIVER_SETUP", "The local receiver setup is unavailable in this installation.") }
            val proceed = {
                AirPlayPersistence.saveWirelessEnabled(activity, wireless)
                LastConnectionProblem.clear(activity)
                PendingReconnect.clear()
                HaloSessionState.update(phase = "connecting", videoReady = false, clearError = true)
                openProjection(reply)
            }
            val start = {
                if (CarPlayBackgroundSession.hasSession()) CarPlayBackgroundSession.stop { main.post { if (!destroyed) proceed() } }
                else proceed()
            }
            val prefs = activity.getSharedPreferences("diplay", Context.MODE_PRIVATE)
            if (Build.VERSION.SDK_INT >= 33 && !permissionGranted("notifications") && !prefs.getBoolean("notification_asked", false)) {
                prefs.edit().putBoolean("notification_asked", true).apply()
                requestPermission("notifications") { start() }
            } else start()
        } catch (e: FacadeFailure) {
            if (e.code != "CONNECTION_STARTING") connectionLaunchInFlight = false
            reply(error(e.code, e.message ?: "Connection unavailable."))
        } catch (_: Exception) {
            connectionLaunchInFlight = false
            HaloSessionState.update(phase = "error", videoReady = false,
                lastError = "The receiver could not start. Review Bluetooth, Wi-Fi and app permissions.")
            reply(error("CONNECTION_FAILED", "The receiver could not start. Review Bluetooth, Wi-Fi and app permissions."))
        }
    }

    private fun openProjection(reply: (JSONObject) -> Unit) {
        val opened = runCatching {
            OwnScreenStart.start(activity, CarPlayScreen.intent(activity).addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
        }.getOrDefault(false)
        if (opened) {
            reply(ok(obj("opened" to true, "state" to getState())))
        } else {
            connectionLaunchInFlight = false
            HaloSessionState.update(phase = "error", videoReady = false,
                lastError = "Android could not open the CarPlay display.")
            reply(error("OPEN_FAILED", "Android could not open the CarPlay display."))
        }
        publish()
    }

    private fun requestPermission(kind: String, completion: (Boolean) -> Unit) {
        val permissions = permissionNames(kind)
        if (permissionGranted(kind)) { completion(true); return }
        if (permissionCompletion != null) fail("PERMISSION_BUSY", "Finish the Android permission prompt first.")
        permissionKind = kind
        permissionCompletion = completion
        try { permissionLauncher.launch(permissions) }
        catch (error: RuntimeException) {
            permissionKind = null
            permissionCompletion = null
            throw error
        }
    }

    private fun permissionNames(kind: String): Array<String> = when (kind) {
        // Pairing happens in Android Settings. The receiver connects to bonded devices and does not scan.
        "bluetooth" -> if (Build.VERSION.SDK_INT >= 31) arrayOf(Manifest.permission.BLUETOOTH_CONNECT) else emptyArray()
        "microphone" -> arrayOf(Manifest.permission.RECORD_AUDIO)
        "notifications" -> if (Build.VERSION.SDK_INT >= 33) arrayOf(Manifest.permission.POST_NOTIFICATIONS) else emptyArray()
        "location" -> arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        "nearbyWifi" -> if (Build.VERSION.SDK_INT >= 33) arrayOf(Manifest.permission.NEARBY_WIFI_DEVICES) else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        "camera" -> arrayOf(Manifest.permission.CAMERA)
        "blePack" -> if (Build.VERSION.SDK_INT >= 31) arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_ADVERTISE) else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        else -> throw IllegalArgumentException("Unsupported permission")
    }

    private fun permissionGranted(kind: String): Boolean = when (kind) {
        "location" -> activity.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        else -> permissionNames(kind).all { activity.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }
    }

    @SuppressLint("MissingPermission") // permissionGranted checks BLUETOOTH_CONNECT on Android 12+.
    private fun bondedDevices(): List<BluetoothDevice> {
        if (!permissionGranted("bluetooth")) return emptyList()
        return runCatching { activity.getSystemService(BluetoothManager::class.java)?.adapter?.bondedDevices.orEmpty().sortedBy { it.name ?: "" } }.getOrDefault(emptyList())
    }

    @SuppressLint("MissingPermission") // All entries come from permission-checked bondedDevices().
    private fun phones(): JSONArray {
        val selected = DiPlayPreferences.phoneAddress(activity)
        val entries = JSONArray()
        bondedDevices().forEach { device ->
            val token = phoneTokens.entries.firstOrNull { it.value == device.address }?.key
                ?: UUID.randomUUID().toString().also { phoneTokens[it] = device.address }
            entries.put(obj("id" to token, "name" to (device.name ?: "Paired phone"), "selected" to (selected == device.address)))
        }
        return entries
    }

    @SuppressLint("MissingPermission") // Permission denial is represented as unavailable, not a crash.
    private fun bluetoothEnabled(): Boolean = runCatching {
        activity.getSystemService(BluetoothManager::class.java)?.adapter?.isEnabled == true
    }.getOrDefault(false)
    private fun wifiEnabled(): Boolean = runCatching {
        (activity.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager)?.isWifiEnabled == true
    }.getOrDefault(false)

    private fun openSystemSettings(page: String) {
        val intent = when (page) {
            "bluetooth" -> Intent(Settings.ACTION_BLUETOOTH_SETTINGS)
            "wifi" -> Intent(Settings.ACTION_WIFI_SETTINGS)
            "hotspot" -> Intent("android.settings.TETHER_SETTINGS")
            "location" -> Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)
            "app" -> Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${activity.packageName}"))
            else -> throw IllegalArgumentException("Unsupported settings page")
        }
        try { activity.startActivity(intent) }
        catch (_: android.content.ActivityNotFoundException) {
            activity.startActivity(Intent(Settings.ACTION_SETTINGS))
        }
    }

    private fun saveNetwork(payload: JSONObject) {
        val mode = text(payload, "mode", 20)
        require(mode == "manual" || mode == "existing")
        val ssid = text(payload, "ssid", 32).trim()
        val password = if (payload.has("password")) text(payload, "password", 63) else if (mode == "manual")
            AirPlayPersistence.loadManualHotspotPassphrase(activity) else AirPlayPersistence.loadExistingWifiPassphrase(activity)
        if (ManualHotspotValidation.error(ssid, password) != null) fail("INVALID_NETWORK", "Use a Wi-Fi name of 1–32 bytes and an empty password or 8–63 characters.")
        if (mode == "manual") {
            AirPlayPersistence.saveManualHotspotSsid(activity, ssid)
            AirPlayPersistence.saveManualHotspotPassphrase(activity, password)
            AirPlayPersistence.saveManualHotspotSecurity(activity, ManualHotspotValidation.securityFor(password))
        } else AirPlayPersistence.saveExistingWifiCredentials(activity, ssid, password)
        markReconnect()
    }

    private fun saveSafeArea(payload: JSONObject) {
        val display = CarPlayBackgroundSession.snapshot()?.display ?: fail("NO_DISPLAY", "Connect once before adjusting the CarPlay safe area.")
        val left = integer(payload.get("left")); val top = integer(payload.get("top"))
        val right = integer(payload.get("right")); val bottom = integer(payload.get("bottom"))
        require(left >= 0 && top >= 0 && right >= 0 && bottom >= 0)
        require(left + right < display.windowWidth && top + bottom < display.windowHeight)
        AirPlayPersistence.saveSafeAreaRect(activity, display.windowWidth, display.windowHeight,
            SafeAreaRect(left, top, display.windowWidth - right, display.windowHeight - bottom))
        markReconnect()
    }

    private fun safeArea(): JSONObject {
        val display = CarPlayBackgroundSession.snapshot()?.display ?: return obj("available" to false)
        val width = display.windowWidth; val height = display.windowHeight
        if (width <= 0 || height <= 0) return obj("available" to false)
        val rect = AirPlayPersistence.loadSafeAreaRect(activity, width, height)?.clampTo(width, height)
        return obj("available" to true, "width" to width, "height" to height,
            "left" to (rect?.left ?: 0), "top" to (rect?.top ?: 0),
            "right" to (width - (rect?.right ?: width)), "bottom" to (height - (rect?.bottom ?: height)))
    }

    private fun pictureAvailable(): Boolean = CarPlayScreen.current()?.haloPictureAvailable() == true
    private fun videoReady(): Boolean = HaloSessionState.snapshot().optBoolean("videoReady", false)

    private data class Setting(
        val key: String, val label: String, val group: String, val type: String,
        val read: () -> Any, val write: (Any) -> Unit,
        val options: List<Pair<Any, String>> = emptyList(),
        val min: Int = 0, val max: Int = 0, val step: Int = 1,
        val reconnect: Boolean = false, val advanced: Boolean = false,
        val description: String = "",
    )

    private fun definitions(): List<Setting> {
        val c = activity
        val list = mutableListOf<Setting>()
        fun toggle(key: String, label: String, group: String, get: () -> Boolean, set: (Boolean) -> Unit,
                   reconnect: Boolean = false, advanced: Boolean = false, description: String = "") {
            list += Setting(key, label, group, "toggle", get, { set(boolean(it)) }, reconnect = reconnect, advanced = advanced, description = description)
        }
        fun select(key: String, label: String, group: String, get: () -> Any, set: (Any) -> Unit,
                   options: List<Pair<Any, String>>, reconnect: Boolean = false, advanced: Boolean = false, description: String = "") {
            list += Setting(key, label, group, "select", get, set, options, reconnect = reconnect, advanced = advanced, description = description)
        }
        fun range(key: String, label: String, group: String, get: () -> Int, set: (Int) -> Unit,
                  min: Int, max: Int, step: Int = 1, reconnect: Boolean = false, advanced: Boolean = false, description: String = "") {
            list += Setting(key, label, group, "range", get, { set(integer(it)) }, min = min, max = max, step = step,
                reconnect = reconnect, advanced = advanced, description = description)
        }
        select("theme", "Appearance", "interface", { AirPlayPersistence.loadAppAppearance(c).key },
            { AirPlayPersistence.saveAppAppearance(c, AppAppearance.fromKey(it as String)) }, options("dark" to "Dark", "light" to "Light", "auto" to "Automatic"))
        select("accent", "Glass accent tint", "interface", { ui.getString("accent", "aurora") ?: "aurora" },
            { ui.edit().putString("accent", it as String).apply() },
            options("aurora" to "Aurora mint", "cobalt" to "Cobalt blue", "amber" to "Amber glow", "crimson" to "Night crimson", "emerald" to "Emerald"),
            description = "Tints highlights, controls and active states across HaloPlay.")
        select("wallpaper", "HaloPlay background", "interface", { ui.getString("wallpaper", "aurora") ?: "aurora" },
            { ui.edit().putString("wallpaper", it as String).apply() },
            options("aurora" to "Aurora glass", "maverick" to "Maverick", "stealth" to "Stealth black (OLED)", "custom" to "Custom photo"),
            description = "Changes the HaloPlay surround only. Choose the iPhone's CarPlay wallpaper inside CarPlay Settings.")
        toggle("floatingPill", "Floating quick-control pill", "interface", { ui.getBoolean("floatingPill", true) },
            { ui.edit().putBoolean("floatingPill", it).apply() },
            description = "Show a compact edge tab during full-screen CarPlay for brightness, day/night, Siri and nav volume.")
        toggle("lightGlass", "Lighter glass effects", "interface", { ui.getBoolean("lightGlass", false) },
            { ui.edit().putBoolean("lightGlass", it).apply() }, description = "Use simpler glass effects for a smoother interface.")
        toggle("keepAwake", "Keep screen awake", "interface", { ui.getBoolean("keepAwake", true) },
            { ui.edit().putBoolean("keepAwake", it).apply(); applyWindowPreferences() }, description = "While a HaloPlay screen is open.")
        range("brightness", "Screen brightness", "interface", { ui.getInt("brightness", 85) },
            { ui.edit().putInt("brightness", it).apply(); applyWindowPreferences() }, 10, 100, 5, description = "Applies to HaloPlay windows only.")
        toggle("autoConnect", "Connect when HaloPlay opens", "connection", { DiPlayPreferences.autoConnect(c) }, { DiPlayPreferences.saveAutoConnect(c, it) })
        toggle("bluetoothAutoConnect", "Connect when the paired iPhone returns", "connection", { DiPlayPreferences.connectOnPhoneBluetooth(c) },
            { DiPlayPreferences.saveConnectOnPhoneBluetooth(c, it) }, advanced = true,
            description = "Android may restrict opening an app in the background. Uses only the iPhone you selected.")
        select("defaultTransport", "Preferred connection", "connection", { DiPlayPreferences.defaultConnectionMode(c).key },
            { DiPlayPreferences.saveDefaultConnectionMode(c, DefaultConnectionMode.fromKey(it as String)) }, options("last_used" to "Last used", "wireless" to "Wireless", "usb" to "USB"))
        select("wirelessMode", "Wireless network", "connection", { wirelessModeKey(AirPlayPersistence.loadWirelessHotspotMode(c)) },
            { AirPlayPersistence.saveWirelessHotspotMode(c, wirelessMode(it as String)) },
            options("wifi_p2p" to "Wi-Fi Direct", "manual" to "Android hotspot", "existing_wifi" to "Existing Wi-Fi"), reconnect = true,
            description = "Wi-Fi Direct creates the local link. Other modes need your network details.")
        toggle("locationReporting", "Share Android location with CarPlay", "connection", { AirPlayPersistence.loadLocationReportingEnabled(c) },
            { AirPlayPersistence.saveLocationReportingEnabled(c, it) }, reconnect = true, description = "Requires precise location permission. Location is sent locally to your iPhone.")
        select("carPlayAppearance", "CarPlay appearance", "display", { AirPlayPersistence.loadCarPlayNightMode(c).key },
            { AirPlayPersistence.saveCarPlayNightMode(c, CarPlayNightMode.fromKey(it as String)) },
            options("system" to "Follow Android", "day" to "Day", "night" to "Night", "ambient" to "Ambient light", "schedule" to "Schedule"),
            description = "Sends an appearance request to the iPhone.")
        range("nightStart", "Night begins (minutes after midnight)", "display", { AirPlayPersistence.loadCarPlayNightSchedule(c).startMinute },
            { val current = AirPlayPersistence.loadCarPlayNightSchedule(c); require(it != current.endMinute); AirPlayPersistence.saveCarPlayNightSchedule(c, current.copy(startMinute = it)) }, 0, 1439, advanced = true)
        range("nightEnd", "Day begins (minutes after midnight)", "display", { AirPlayPersistence.loadCarPlayNightSchedule(c).endMinute },
            { val current = AirPlayPersistence.loadCarPlayNightSchedule(c); require(it != current.startMinute); AirPlayPersistence.saveCarPlayNightSchedule(c, current.copy(endMinute = it)) }, 0, 1439, advanced = true)
        range("resolution", "Video resolution (%)", "display", { AirPlayPersistence.loadDisplayScalePercent(c) }, { AirPlayPersistence.saveDisplayScalePercent(c, it) }, 30, 160, reconnect = true)
        select("uiScale", "CarPlay text and controls", "display", { AirPlayPersistence.loadWidthPhysicalMm(c) },
            { AirPlayPersistence.saveWidthPhysicalMm(c, integer(it)) }, options(350 to "Compact", 300 to "Standard", 250 to "Large"), reconnect = true)
        range("fps", "Frame rate", "display", { AirPlayPersistence.loadFps(c) }, { AirPlayPersistence.saveFps(c, it) }, 30, 60, 5, reconnect = true)
        select("dock", "CarPlay dock", "display", { CarPlayDock.load(c).name.lowercase() },
            { CarPlayDock.save(c, CarPlayDock.valueOf((it as String).uppercase())) },
            options("automatic" to "Automatic", "driver_side" to "Side", "bottom" to "Bottom"), reconnect = true)
        toggle("hideStatusBar", "Hide Android status bar", "display", { AirPlayPersistence.loadHideTopBar(c) },
            { AirPlayPersistence.saveHideTopBar(c, it); CarPlayScreen.current()?.haloApplyWindowPreferences() }, reconnect = true)
        toggle("hideNavigationBar", "Hide Android navigation bar", "display", { AirPlayPersistence.loadHideBottomBar(c) },
            { AirPlayPersistence.saveHideBottomBar(c, it); CarPlayScreen.current()?.haloApplyWindowPreferences() }, reconnect = true)
        val routes = options(0 to "Automatic", 3 to "Media speaker", 1 to "System sounds", 5 to "Notifications")
        select("mediaRoute", "Music output", "audio", { AirPlayPersistence.loadMediaAudioChannel(c) }, { AirPlayPersistence.saveMediaAudioChannel(c, integer(it)) }, routes, reconnect = true)
        select("navigationRoute", "Navigation output", "audio", { AirPlayPersistence.loadNavigationAudioChannel(c) }, { AirPlayPersistence.saveNavigationAudioChannel(c, integer(it)) }, routes, reconnect = true)
        range("navigationGain", "Navigation volume trim (dB)", "audio", { AirPlayPersistence.loadNavigationAudioAttenuationDb(c) },
            { AirPlayPersistence.saveNavigationAudioAttenuationDb(c, it); CarPlayBackgroundSession.snapshot()?.sink?.setNavigationAttenuationDb(it) }, -20, 0)
        select("wirelessBuffer", "Wireless music buffer", "audio", { AirPlayPersistence.loadMediaBufferMillis(c, true) },
            { AirPlayPersistence.saveMediaBufferMillis(c, true, integer(it)) }, listOf(300, 500, 1000).map { it to "$it ms" }, reconnect = true, advanced = true)
        select("wiredBuffer", "USB music buffer", "audio", { AirPlayPersistence.loadMediaBufferMillis(c, false) },
            { AirPlayPersistence.saveMediaBufferMillis(c, false, integer(it)) }, listOf(50, 100, 150, 200, 300, 400, 500, 600, 700, 800, 900, 1000).map { it to "$it ms" }, reconnect = true, advanced = true)
        toggle("callSpeaker", "Use speaker for calls", "audio", { AirPlayPersistence.loadCallSpeakerphone(c) }, { AirPlayPersistence.saveCallSpeakerphone(c, it) }, description = "Applies when the next call starts.")
        toggle("echoCancellation", "Call echo cancellation", "audio", { AirPlayPersistence.loadCallEchoCancellation(c) }, { AirPlayPersistence.saveCallEchoCancellation(c, it) }, reconnect = true)
        toggle("voiceFilter", "Call voice filter", "audio", { AirPlayPersistence.loadCallVoiceFilter(c) }, { AirPlayPersistence.saveCallVoiceFilter(c, it) }, reconnect = true)
        toggle("audioFocus", "Manage Android audio focus", "audio", { AirPlayPersistence.loadAudioFocusEnabled(c) }, { AirPlayPersistence.saveAudioFocusEnabled(c, it) }, reconnect = true, advanced = true)
        toggle("navigationFocus", "Lower other audio for guidance", "audio", { AirPlayPersistence.loadNavigationPromptAudioFocus(c) }, { AirPlayPersistence.saveNavigationPromptAudioFocus(c, it) }, reconnect = true, advanced = true)
        toggle("audioAutoYield", "Yield to other Android audio", "audio", { AirPlayPersistence.loadAudioFocusAutoYield(c) }, { AirPlayPersistence.saveAudioFocusAutoYield(c, it) }, reconnect = true, advanced = true)
        toggle("bufferedAudio", "Buffered music (experimental)", "audio", { AirPlayPersistence.loadMainBufferedAudio(c) }, { AirPlayPersistence.saveMainBufferedAudio(c, it) }, reconnect = true, advanced = true)
        toggle("hevc", "HEVC video (experimental)", "display", { AirPlayPersistence.loadHevcEnabled(c) }, { AirPlayPersistence.saveHevcEnabled(c, it) }, reconnect = true, advanced = true)
        toggle("directVideo", "Direct video output (experimental)", "display", { AirPlayPersistence.loadDirectVideoOutput(c) }, { AirPlayPersistence.saveDirectVideoOutput(c, it) }, reconnect = true, advanced = true, description = "May reduce latency. Picture adjustments are unavailable with a direct surface.")
        toggle("smoothVideo", "Smooth video timing", "display", { AirPlayPersistence.loadSmoothVideo(c) }, { AirPlayPersistence.saveSmoothVideo(c, it) }, reconnect = true, advanced = true)
        toggle("gloveMode", "Glove mode", "biker", { ui.getBoolean("gloveMode", false) },
            { ui.edit().putBoolean("gloveMode", it).apply() },
            description = "Oversized, high-contrast touch targets designed for riding gloves.")
        toggle("sunlightBoost", "Sunlight boost", "biker", { ui.getBoolean("sunlightBoost", false) },
            { ui.edit().putBoolean("sunlightBoost", it).apply(); applyWindowPreferences() },
            description = "Max screen brightness and high-contrast borders for direct sun.")
        toggle("thermalGuard", "Thermal guard", "biker", { ui.getBoolean("thermalGuard", true) },
            { ui.edit().putBoolean("thermalGuard", it).apply(); applyWindowPreferences() },
            description = "Warns at 42 °C and automatically dims screen brightness at 46 °C to prevent overheating.")
        toggle("telemetryHud", "Ride telemetry HUD strip", "biker", { ui.getBoolean("telemetryHud", true) },
            { ui.edit().putBoolean("telemetryHud", it).apply() },
            description = "Show live GPS speed, lean angle, battery and device temperature along the top edge.")
        select("speedUnit", "Speed unit", "biker", { ui.getString("speedUnit", "kmh") ?: "kmh" },
            { ui.edit().putString("speedUnit", it as String).apply() },
            options("kmh" to "km/h", "mph" to "mph"))
        select("handlebarProfile", "Handlebar & intercom controls", "biker", { ui.getString("handlebarProfile", "off") ?: "off" },
            { ui.edit().putString("handlebarProfile", it as String).apply() },
            options("off" to "Off", "wonderwheel" to "WonderWheel / D-Pad", "media_remote" to "Bluetooth handlebar remote", "intercom" to "Helmet intercom (Cardo / Sena)"),
            description = "Map Bluetooth handlebar or helmet buttons to Siri, track skip, volume and day/night.")
        toggle("ignitionAutoStart", "Auto-start on bike power", "biker", { ui.getBoolean("ignitionAutoStart", false) },
            { ui.edit().putBoolean("ignitionAutoStart", it).apply() },
            description = "Launch HaloPlay and connect when USB charger or ignition power turns on.")
        toggle("ignitionAutoStop", "Auto-disconnect on power off", "biker", { ui.getBoolean("ignitionAutoStop", false) },
            { ui.edit().putBoolean("ignitionAutoStop", it).apply() },
            description = "Cleanly end CarPlay 10 seconds after bike power turns off.")
        toggle("crashAlertEnabled", "Offline crash alert", "biker", { ui.getBoolean("crashAlertEnabled", false) },
            { ui.edit().putBoolean("crashAlertEnabled", it).apply() },
            description = "Detects high-G impact followed by no movement and shows a 15-second cancel countdown before alerting your emergency contact.")
        select("rearCamSource", "Rear-view / dashcam source", "pack", { ui.getString("rearCamSource", "usb_uvc") ?: "usb_uvc" },
            { ui.edit().putString("rearCamSource", it as String).apply() },
            options("usb_uvc" to "USB-C UVC camera", "phone_rear" to "Phone rear camera", "wifi_stream" to "Wi-Fi action cam (GoPro / Insta360)"),
            description = "Choose the camera feed shown in the Rear-View PiP overlay.")
        toggle("rearCamMirror", "Mirror rear-view PiP", "pack", { ui.getBoolean("rearCamMirror", true) },
            { ui.edit().putBoolean("rearCamMirror", it).apply() },
            description = "Flip the preview horizontally like a rear-view mirror.")
        toggle("packRadarEnabled", "Offline Pack Radar (BLE)", "pack", { ui.getBoolean("packRadarEnabled", false) },
            { ui.edit().putBoolean("packRadarEnabled", it).apply(); packRadar.sync() },
            description = "Broadcasts and scans local BLE beacons between HaloPlay bikes—no cell signal required.")
        toggle("packIntercomEnabled", "Pack Mesh Intercom", "pack", { ui.getBoolean("packIntercomEnabled", false) },
            { ui.edit().putBoolean("packIntercomEnabled", it).apply(); packIntercom.sync() },
            description = "Local Wi-Fi group voice intercom among bikes in your pack. Works with any Bluetooth helmet headset.")
        select("packIntercomMode", "Intercom mic mode", "pack", { ui.getString("packIntercomMode", "ptt") ?: "ptt" },
            { ui.edit().putString("packIntercomMode", it as String).apply() },
            options("ptt" to "Push-to-Talk (PTT)", "vox" to "Hands-free voice (VOX)", "open" to "Open mic"))
        toggle("packIntercomBtSco", "Route intercom to Bluetooth helmet", "pack", { ui.getBoolean("packIntercomBtSco", true) },
            { ui.edit().putBoolean("packIntercomBtSco", it).apply(); if (ui.getBoolean("packIntercomEnabled", false)) { packIntercom.stop(); packIntercom.sync() } },
            description = "Use any paired Bluetooth helmet receiver (Cardo, Sena, generic BT) for pack audio and mic.")
        return list
    }

    private fun setSetting(key: String, value: Any, reply: (JSONObject) -> Unit) {
        val definition = definitions().firstOrNull { it.key == key } ?: fail("UNKNOWN_SETTING", "This setting is not available.")
        when (definition.type) {
            "toggle" -> boolean(value)
            "range" -> { val number = integer(value); require(number in definition.min..definition.max && (number - definition.min) % definition.step == 0) }
            "select" -> require(definition.options.any { option -> if (option.first is Number && value is Number) (option.first as Number).toDouble() == value.toDouble() else option.first == value })
        }
        if (key == "locationReporting" && value == true && !permissionGranted("location")) {
            requestPermission("location") { granted ->
                if (granted) { definition.write(value); markReconnect(); changed(reply) }
                else reply(error("LOCATION_REQUIRED", "Precise location was not granted. Location sharing remains off."))
            }
            return
        }
        if (key == "bluetoothAutoConnect" && value == true && !permissionGranted("bluetooth")) {
            requestPermission("bluetooth") { granted ->
                if (granted) { definition.write(value); changed(reply) }
                else reply(error("BLUETOOTH_PERMISSION_REQUIRED", "Nearby devices permission was not granted. Automatic connection remains off."))
            }
            return
        }
        if (key == "packRadarEnabled" && value == true && !permissionGranted("blePack")) {
            requestPermission("blePack") { granted ->
                if (granted) { definition.write(value); changed(reply) }
                else reply(error("BLUETOOTH_PERMISSION_REQUIRED", "Bluetooth scan/advertise permission was not granted. Pack Radar remains off."))
            }
            return
        }
        if (key == "packIntercomEnabled" && value == true && !permissionGranted("microphone")) {
            requestPermission("microphone") { granted ->
                if (granted) { definition.write(value); changed(reply) }
                else reply(error("MICROPHONE_REQUIRED", "Microphone permission was not granted. Pack Intercom remains off."))
            }
            return
        }
        if (definition.read() != value) {
            definition.write(value)
            if (key in setOf("theme", "carPlayAppearance", "nightStart", "nightEnd"))
                CarPlayScreen.current()?.haloApplyWindowPreferences()
            if (definition.reconnect) {
                val wireless = AirPlayPersistence.loadWirelessEnabled(activity)
                if (!(key == "wirelessBuffer" && !wireless) && !(key == "wiredBuffer" && wireless)) markReconnect()
            }
        }
        changed(reply)
    }

    private fun schema(): JSONArray {
        val definitions = definitions()
        val groups = linkedMapOf("interface" to "HaloPlay", "biker" to "Motorcycle & Ride", "pack" to "Pack Radar & Camera", "connection" to "Connection", "display" to "Display", "audio" to "Audio")
        return JSONArray().apply {
            groups.forEach { (id, title) ->
                put(obj("id" to id, "title" to title, "description" to "", "items" to JSONArray().apply {
                    definitions.filter { it.group == id }.forEach { setting ->
                        val description = listOf(setting.description,
                            if (setting.reconnect) "Saved for the next connection. Reconnect when you are ready." else "").filter { it.isNotEmpty() }.joinToString(" ")
                        put(obj("key" to setting.key, "label" to setting.label, "type" to setting.type,
                            "description" to description, "advanced" to setting.advanced,
                            "requiresReconnect" to setting.reconnect, "min" to setting.min,
                            "max" to setting.max, "step" to setting.step,
                            "options" to JSONArray().apply { setting.options.forEach { put(obj("value" to it.first, "label" to it.second)) } }))
                    }
                }))
            }
        }
    }

    private fun customWallpaperFile(): File = File(activity.filesDir, "haloplay_custom_wallpaper.jpg")

    private fun clearCustomWallpaper() {
        runCatching { customWallpaperFile().delete() }
        cachedWallpaperStamp = -1L
        cachedWallpaperDataUrl = null
    }

    private fun saveCustomWallpaper(uri: Uri): Boolean = runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        activity.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) } ?: return false
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return false
        val maxDim = 960
        var sample = 1
        while (bounds.outWidth / sample > maxDim * 2 || bounds.outHeight / sample > maxDim * 2) sample *= 2
        val decoded = activity.contentResolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample })
        } ?: return false
        val scale = minOf(1f, maxDim.toFloat() / maxOf(decoded.width, decoded.height).toFloat())
        val finalBitmap = if (scale < 1f) {
            Bitmap.createScaledBitmap(decoded, maxOf(1, (decoded.width * scale).toInt()), maxOf(1, (decoded.height * scale).toInt()), true)
                .also { if (it !== decoded) decoded.recycle() }
        } else decoded
        val out = ByteArrayOutputStream()
        try {
            if (!finalBitmap.compress(Bitmap.CompressFormat.JPEG, 76, out)) return false
        } finally {
            finalBitmap.recycle()
        }
        val bytes = out.toByteArray()
        if (bytes.isEmpty() || bytes.size > 512 * 1024) return false
        customWallpaperFile().writeBytes(bytes)
        cachedWallpaperStamp = -1L
        cachedWallpaperDataUrl = null
        true
    }.getOrDefault(false)

    private fun customWallpaperState(): JSONObject {
        val file = customWallpaperFile()
        val exists = file.isFile && file.length() in 1..(512 * 1024)
        val active = exists && ui.getString("wallpaper", "aurora") == "custom"
        val dataUrl = if (active) {
            val stamp = file.lastModified() xor file.length()
            if (stamp != cachedWallpaperStamp || cachedWallpaperDataUrl == null) {
                cachedWallpaperDataUrl = runCatching {
                    "data:image/jpeg;base64," + Base64.encodeToString(file.readBytes(), Base64.NO_WRAP)
                }.getOrNull()
                cachedWallpaperStamp = stamp
            }
            cachedWallpaperDataUrl
        } else null
        return obj("available" to exists, "active" to active, "dataUrl" to dataUrl)
    }

    private fun applyWindowPreferences() {
        if (ui.getBoolean("keepAwake", true)) activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else activity.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val thermalHot = ui.getBoolean("thermalGuard", true) && HaloBikerState.thermalState == "hot"
        val sunlight = ui.getBoolean("sunlightBoost", false)
        val targetBrightness = when {
            thermalHot -> 0.55f
            sunlight -> 1.0f
            else -> ui.getInt("brightness", 85).coerceIn(10, 100) / 100f
        }
        activity.window.attributes = activity.window.attributes.apply {
            screenBrightness = targetBrightness
        }
    }

    private fun diagnostics(): JSONObject = obj(
        "version" to appVersion(), "androidVersion" to Build.VERSION.RELEASE,
        "deviceModel" to Build.MODEL, "localOnly" to true,
        "sessionRunning" to CarPlayBackgroundSession.hasSession(),
        "sessionActive" to CarPlayBackgroundSession.active, "videoReady" to videoReady(),
        "lastProblem" to (LastConnectionProblem.homeLine(activity) ?: "No recent connection problem"),
        "note" to "This summary excludes device addresses, pairing records, passwords and authentication material.",
    )

    private fun appVersion(): String = runCatching {
        activity.packageManager.getPackageInfo(activity.packageName, 0).versionName ?: ""
    }.getOrDefault("")
    private fun reconnectRequired(): Boolean = PendingReconnect.isPending(CarPlayBackgroundSession.snapshot()?.controller)
    private fun markReconnect() { CarPlayBackgroundSession.snapshot()?.controller?.let { PendingReconnect.mark(it) } }
    private fun changed(reply: (JSONObject) -> Unit) { val state = getState(); reply(ok(obj("state" to state, "reconnectRequired" to reconnectRequired()))); publish() }
    private fun publish() {
        if (destroyed) return
        val state = getState()
        val encoded = state.toString()
        if (encoded != lastPublished) {
            lastPublished = encoded
            // A closing WebView must never interrupt the native receiver's state callback.
            runCatching { emit(obj("type" to "state", "state" to state)) }
        }
    }
    private fun wirelessModeKey(mode: WirelessHotspotMode): String = when (mode) {
        WirelessHotspotMode.MANUAL -> "manual"
        WirelessHotspotMode.EXISTING_WIFI -> "existing_wifi"
        else -> "wifi_p2p"
    }
    private fun wirelessMode(key: String): WirelessHotspotMode = when (key) {
        "wifi_p2p" -> WirelessHotspotMode.WIFI_P2P
        "manual" -> WirelessHotspotMode.MANUAL
        "existing_wifi" -> WirelessHotspotMode.EXISTING_WIFI
        else -> throw IllegalArgumentException("Unsupported wireless mode")
    }
    private class FacadeFailure(val code: String, message: String) : RuntimeException(message)
    private fun fail(code: String, message: String): Nothing = throw FacadeFailure(code, message)
    private fun text(payload: JSONObject, key: String, max: Int): String {
        val value = payload.get(key); require(value is String && value.length <= max && '\u0000' !in value); return value
    }
    private fun boolean(value: Any): Boolean { require(value is Boolean); return value }
    private fun integer(value: Any): Int {
        require(value is Number && value.toDouble().isFinite() && value.toDouble() == value.toInt().toDouble()); return value.toInt()
    }
    private fun options(vararg values: Pair<Any, String>): List<Pair<Any, String>> = values.toList()
    private fun obj(vararg values: Pair<String, Any?>): JSONObject = JSONObject().apply { values.forEach { put(it.first, it.second ?: JSONObject.NULL) } }
    private fun ok(result: JSONObject): JSONObject = obj("ok" to true, "result" to result)
    private fun error(code: String, message: String): JSONObject = obj("ok" to false, "error" to obj("code" to code, "message" to message))
    private fun once(callback: (JSONObject) -> Unit): (JSONObject) -> Unit {
        var sent = false
        return { response -> if (!sent && !destroyed) { sent = true; callback(response) } }
    }
}
