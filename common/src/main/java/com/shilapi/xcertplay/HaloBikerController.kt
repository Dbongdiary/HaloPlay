// SPDX-License-Identifier: AGPL-3.0-or-later
// HaloPlay motorcycle rider features: telemetry HUD, lean angle, thermal guard,
// rain-lock, Bluetooth handlebar/intercom key mapping, and offline crash alert.
package com.shilapi.xcertplay

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.net.Uri
import android.os.BatteryManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import org.json.JSONObject
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** Shared runtime state for HaloPlay's motorcycle/biker controls across activities. */
internal object HaloBikerState {
    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    @Volatile var rainLockActive: Boolean = false
        private set
    @Volatile var speedKmh: Int = 0
        private set
    @Volatile var hasGpsSpeed: Boolean = false
        private set
    @Volatile var leanAngleDeg: Int = 0
        private set
    @Volatile var maxLeanLeftDeg: Int = 0
        private set
    @Volatile var maxLeanRightDeg: Int = 0
        private set
    @Volatile var batteryPercent: Int = -1
        private set
    @Volatile var charging: Boolean = false
        private set
    @Volatile var tempC: Float = 0f
        private set
    @Volatile var thermalState: String = "normal" // normal | warm | hot
        private set
    @Volatile var crashState: String = "idle" // idle | countdown | alerting
        private set
    @Volatile var crashSecondsLeft: Int = 0
        private set
    @Volatile var lastLat: Double? = null
        private set
    @Volatile var lastLon: Double? = null
        private set

    fun observe(listener: () -> Unit): () -> Unit {
        listeners += listener
        return { listeners.remove(listener) }
    }

    private fun notifyListeners() {
        listeners.forEach { runCatching { it() } }
    }

    fun setRainLock(enabled: Boolean) {
        if (rainLockActive == enabled) return
        rainLockActive = enabled
        notifyListeners()
    }

    fun updateBattery(percent: Int, isCharging: Boolean, temperatureC: Float) {
        val nextThermal = classifyThermal(temperatureC)
        val changed = batteryPercent != percent || charging != isCharging ||
            abs(tempC - temperatureC) >= 0.4f || thermalState != nextThermal
        batteryPercent = percent
        charging = isCharging
        tempC = temperatureC
        thermalState = nextThermal
        if (changed) notifyListeners()
    }

    fun updateSpeed(metersPerSecond: Float, lat: Double?, lon: Double?) {
        val kmh = (metersPerSecond.coerceAtLeast(0f) * 3.6f).roundToInt()
        val changed = !hasGpsSpeed || speedKmh != kmh
        hasGpsSpeed = true
        speedKmh = kmh
        lastLat = lat
        lastLon = lon
        if (changed) notifyListeners()
    }

    fun updateLean(angleDeg: Int) {
        val clamped = angleDeg.coerceIn(-65, 65)
        var changed = leanAngleDeg != clamped
        leanAngleDeg = clamped
        if (clamped < 0 && -clamped > maxLeanLeftDeg) {
            maxLeanLeftDeg = -clamped
            changed = true
        } else if (clamped > 0 && clamped > maxLeanRightDeg) {
            maxLeanRightDeg = clamped
            changed = true
        }
        if (changed) notifyListeners()
    }

    fun resetMaxLean() {
        maxLeanLeftDeg = 0
        maxLeanRightDeg = 0
        notifyListeners()
    }

    fun updateCrash(state: String, secondsLeft: Int) {
        if (crashState == state && crashSecondsLeft == secondsLeft) return
        crashState = state
        crashSecondsLeft = secondsLeft
        notifyListeners()
    }

    fun classifyThermal(temperatureC: Float): String = when {
        temperatureC >= 46f -> "hot"
        temperatureC >= 42f -> "warm"
        else -> "normal"
    }

    fun speedDisplay(unit: String): Int =
        if (unit == "mph") (speedKmh * 0.621371f).roundToInt() else speedKmh

    fun snapshot(context: Context): JSONObject {
        val ui = context.getSharedPreferences("haloplay_ui", Context.MODE_PRIVATE)
        val unit = ui.getString("speedUnit", "kmh") ?: "kmh"
        val contact = ui.getString("emergencyContact", "") ?: ""
        val hint = if (contact.length >= 4) "•••${contact.takeLast(4)}" else if (contact.isNotEmpty()) "Saved" else ""
        return JSONObject().apply {
            put("rainLock", rainLockActive)
            put("hasGpsSpeed", hasGpsSpeed)
            put("speed", speedDisplay(unit))
            put("speedUnit", unit)
            put("leanAngle", leanAngleDeg)
            put("maxLeanLeft", maxLeanLeftDeg)
            put("maxLeanRight", maxLeanRightDeg)
            put("batteryPercent", batteryPercent)
            put("charging", charging)
            put("tempC", (tempC * 10f).roundToInt() / 10.0)
            put("thermalState", thermalState)
            put("crashState", crashState)
            put("crashSecondsLeft", crashSecondsLeft)
            put("emergencyContactSet", contact.isNotBlank())
            put("emergencyContactHint", hint)
        }
    }

    fun reset() {
        rainLockActive = false
        speedKmh = 0
        hasGpsSpeed = false
        leanAngleDeg = 0
        maxLeanLeftDeg = 0
        maxLeanRightDeg = 0
        batteryPercent = -1
        charging = false
        tempC = 0f
        thermalState = "normal"
        crashState = "idle"
        crashSecondsLeft = 0
        lastLat = null
        lastLon = null
    }
}

/** Pure, deterministic impact + stationary detector for offline motorcycle crash alerts. */
internal class CrashImpactDetector(
    private val impactThresholdG: Float = 4.5f,
    private val stationaryWindowMs: Long = 5_000L,
    private val stationaryDeltaG: Float = 0.25f,
) {
    private var impactTimestampMs: Long? = null
    private var stationaryStartMs: Long? = null

    fun onAcceleration(ax: Float, ay: Float, az: Float, nowMs: Long): Boolean {
        val g = sqrt(ax * ax + ay * ay + az * az) / SensorManager.GRAVITY_EARTH
        if (g >= impactThresholdG) {
            impactTimestampMs = nowMs
            stationaryStartMs = null
            return false
        }
        val impactAt = impactTimestampMs ?: return false
        if (nowMs - impactAt > 20_000L) {
            reset()
            return false
        }
        val nearRest = abs(g - 1.0f) <= stationaryDeltaG
        if (nearRest) {
            val start = stationaryStartMs ?: nowMs.also { stationaryStartMs = it }
            if (nowMs - start >= stationaryWindowMs) {
                reset()
                return true
            }
        } else {
            stationaryStartMs = null
        }
        return false
    }

    fun reset() {
        impactTimestampMs = null
        stationaryStartMs = null
    }
}

/**
 * Monitors local battery/temperature, accelerometer lean angle & crash impact,
 * and optional GPS speed while HaloPlay is active.
 */
internal class RideTelemetryMonitor(private val context: Context) : SensorEventListener, LocationListener {
    private val main = Handler(Looper.getMainLooper())
    private val ui = context.getSharedPreferences("haloplay_ui", Context.MODE_PRIVATE)
    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
    private val locationManager = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
    private val crashDetector = CrashImpactDetector()
    private var started = false
    private var smoothedLean = 0f
    private var rawLeanDeg = 0f
    private var leanZeroOffsetDeg = ui.getFloat("leanZeroOffset", 0f)
    private var countdownActive = false
    private var countdownSeconds = 0

    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
            val percent = if (level >= 0) (level * 100 / scale).coerceIn(0, 100) else -1
            val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
            val charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
            val tenthsC = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0)
            HaloBikerState.updateBattery(percent, charging, tenthsC / 10f)
        }
    }

    private val crashTick = object : Runnable {
        override fun run() {
            if (!countdownActive) return
            if (countdownSeconds <= 0) {
                countdownActive = false
                HaloBikerState.updateCrash("alerting", 0)
                dispatchEmergencyAlert(context)
                return
            }
            HaloBikerState.updateCrash("countdown", countdownSeconds)
            countdownSeconds -= 1
            main.postDelayed(this, 1000L)
        }
    }

    fun start() {
        if (started) return
        started = true
        leanZeroOffsetDeg = ui.getFloat("leanZeroOffset", 0f)
        runCatching {
            val sticky = context.registerReceiver(batteryReceiver, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            if (sticky != null) batteryReceiver.onReceive(context, sticky)
        }
        sensorManager?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)?.let { accel ->
            runCatching { sensorManager.registerListener(this, accel, SensorManager.SENSOR_DELAY_UI) }
        }
        if (context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED) {
            runCatching {
                locationManager?.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 1f, this, Looper.getMainLooper())
            }
        }
    }

    fun stop() {
        if (!started) return
        started = false
        runCatching { context.unregisterReceiver(batteryReceiver) }
        runCatching { sensorManager?.unregisterListener(this) }
        runCatching { locationManager?.removeUpdates(this) }
    }

    fun zeroLeanAngle() {
        leanZeroOffsetDeg = rawLeanDeg
        ui.edit().putFloat("leanZeroOffset", leanZeroOffsetDeg).apply()
        smoothedLean = 0f
        HaloBikerState.resetMaxLean()
        HaloBikerState.updateLean(0)
    }

    fun startCrashCountdown(seconds: Int = 15) {
        main.removeCallbacks(crashTick)
        countdownActive = true
        countdownSeconds = seconds.coerceIn(5, 60)
        crashTick.run()
    }

    fun cancelCrashCountdown() {
        countdownActive = false
        main.removeCallbacks(crashTick)
        crashDetector.reset()
        HaloBikerState.updateCrash("idle", 0)
    }

    fun sendCrashAlertNow() {
        countdownActive = false
        main.removeCallbacks(crashTick)
        HaloBikerState.updateCrash("alerting", 0)
        dispatchEmergencyAlert(context)
    }

    override fun onSensorChanged(event: SensorEvent) {
        if (event.sensor.type != Sensor.TYPE_ACCELEROMETER || event.values.size < 3) return
        val ax = event.values[0]; val ay = event.values[1]; val az = event.values[2]
        // Compute lateral tilt angle for handlebar-mounted phone (landscape or portrait).
        val angleRad = atan2(ax.toDouble(), sqrt((ay * ay + az * az).toDouble()).coerceAtLeast(0.001))
        rawLeanDeg = Math.toDegrees(angleRad).toFloat()
        val calibrated = rawLeanDeg - leanZeroOffsetDeg
        smoothedLean = smoothedLean * 0.8f + calibrated * 0.2f
        HaloBikerState.updateLean(smoothedLean.roundToInt())

        if (ui.getBoolean("crashAlertEnabled", false) && !countdownActive && HaloBikerState.crashState == "idle") {
            if (crashDetector.onAcceleration(ax, ay, az, SystemClock.elapsedRealtime())) {
                main.post { startCrashCountdown(15) }
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    override fun onLocationChanged(location: Location) {
        if (location.hasBearing() && (!location.hasSpeed() || location.speed > 1.0f)) {
            HaloPackRadarState.ownBearingDeg = location.bearing
        }
        HaloBikerState.updateSpeed(if (location.hasSpeed()) location.speed else 0f, location.latitude, location.longitude)
    }

    @Deprecated("Compatibility callback")
    override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit
    override fun onProviderEnabled(provider: String) = Unit
    override fun onProviderDisabled(provider: String) = Unit

    companion object {
        fun dispatchEmergencyAlert(context: Context) {
            val ui = context.getSharedPreferences("haloplay_ui", Context.MODE_PRIVATE)
            val phone = ui.getString("emergencyContact", "")?.trim().orEmpty()
            val lat = HaloBikerState.lastLat
            val lon = HaloBikerState.lastLon
            val locText = if (lat != null && lon != null) " Location: https://maps.google.com/?q=$lat,$lon" else ""
            val body = "HaloPlay motorcycle crash alert: possible impact detected and rider did not cancel countdown.$locText"
            if (phone.isNotEmpty()) {
                val sms = Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:${Uri.encode(phone)}")).apply {
                    putExtra("sms_body", body)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                if (runCatching { context.startActivity(sms) }.isSuccess) return
            }
            val dial = Intent(Intent.ACTION_DIAL, if (phone.isNotEmpty()) Uri.parse("tel:${Uri.encode(phone)}") else null).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            runCatching { context.startActivity(dial) }
        }
    }
}

/** Maps Bluetooth handlebar controllers (WonderWheel, media remotes) & helmet intercom keys. */
internal object BikerKeyMapper {
    enum class Action {
        NONE,
        NEXT_TRACK,
        PREV_TRACK,
        PLAY_PAUSE,
        SIRI,
        VOLUME_UP,
        VOLUME_DOWN,
        TOGGLE_DAY_NIGHT,
        UNLOCK_RAIN_LOCK,
    }

    private var lastVolDownMs: Long = 0L

    fun mapKey(
        profile: String,
        keyCode: Int,
        rainLockActive: Boolean,
        nowMs: Long = SystemClock.elapsedRealtime(),
    ): Action {
        if (rainLockActive && keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            val prev = lastVolDownMs
            lastVolDownMs = nowMs
            if (prev > 0L && nowMs - prev in 1..600L) {
                lastVolDownMs = 0L
                return Action.UNLOCK_RAIN_LOCK
            }
        }
        return when (profile) {
            "wonderwheel" -> when (keyCode) {
                KeyEvent.KEYCODE_DPAD_RIGHT -> Action.NEXT_TRACK
                KeyEvent.KEYCODE_DPAD_LEFT -> Action.PREV_TRACK
                KeyEvent.KEYCODE_DPAD_UP -> Action.VOLUME_UP
                KeyEvent.KEYCODE_DPAD_DOWN -> Action.VOLUME_DOWN
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> Action.PLAY_PAUSE
                KeyEvent.KEYCODE_VOICE_ASSIST, KeyEvent.KEYCODE_SEARCH -> Action.SIRI
                KeyEvent.KEYCODE_F1, KeyEvent.KEYCODE_MENU -> Action.TOGGLE_DAY_NIGHT
                else -> Action.NONE
            }
            "media_remote" -> when (keyCode) {
                KeyEvent.KEYCODE_MEDIA_NEXT -> Action.NEXT_TRACK
                KeyEvent.KEYCODE_MEDIA_PREVIOUS -> Action.PREV_TRACK
                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE -> Action.PLAY_PAUSE
                KeyEvent.KEYCODE_VOICE_ASSIST, KeyEvent.KEYCODE_SEARCH, KeyEvent.KEYCODE_HEADSETHOOK -> Action.SIRI
                KeyEvent.KEYCODE_CAMERA, KeyEvent.KEYCODE_F1 -> Action.TOGGLE_DAY_NIGHT
                else -> Action.NONE
            }
            "intercom" -> when (keyCode) {
                KeyEvent.KEYCODE_HEADSETHOOK, KeyEvent.KEYCODE_VOICE_ASSIST -> Action.SIRI
                KeyEvent.KEYCODE_MEDIA_NEXT -> Action.NEXT_TRACK
                KeyEvent.KEYCODE_MEDIA_PREVIOUS -> Action.PREV_TRACK
                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE -> Action.PLAY_PAUSE
                KeyEvent.KEYCODE_CALL -> Action.TOGGLE_DAY_NIGHT
                else -> Action.NONE
            }
            else -> Action.NONE
        }
    }

    fun handleKeyEvent(context: Context, event: KeyEvent, controller: com.shilapi.xcertplay.airplay.AirPlayController?): Boolean {
        if (event.action != KeyEvent.ACTION_DOWN || event.repeatCount > 0) return false
        val ui = context.getSharedPreferences("haloplay_ui", Context.MODE_PRIVATE)
        val profile = ui.getString("handlebarProfile", "off") ?: "off"
        val action = mapKey(profile, event.keyCode, HaloBikerState.rainLockActive)
        if (action == Action.NONE) return false
        return when (action) {
            Action.UNLOCK_RAIN_LOCK -> {
                HaloBikerState.setRainLock(false)
                true
            }
            Action.NEXT_TRACK -> controller?.sendMediaButton(CarPlayMediaButton.NEXT_TRACK) == true
            Action.PREV_TRACK -> controller?.sendMediaButton(CarPlayMediaButton.PREVIOUS_TRACK) == true
            Action.PLAY_PAUSE -> controller?.sendMediaButton(CarPlayMediaButton.PLAY_PAUSE) == true
            Action.SIRI -> controller?.requestSiri() == true
            Action.VOLUME_UP -> {
                val am = context.getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager
                am?.adjustStreamVolume(android.media.AudioManager.STREAM_MUSIC, android.media.AudioManager.ADJUST_RAISE, 0)
                true
            }
            Action.VOLUME_DOWN -> {
                val am = context.getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager
                am?.adjustStreamVolume(android.media.AudioManager.STREAM_MUSIC, android.media.AudioManager.ADJUST_LOWER, 0)
                true
            }
            Action.TOGGLE_DAY_NIGHT -> {
                val next = if (AirPlayPersistence.loadCarPlayNightMode(context) == CarPlayNightMode.NIGHT) {
                    CarPlayNightMode.DAY
                } else {
                    CarPlayNightMode.NIGHT
                }
                AirPlayPersistence.saveCarPlayNightMode(context, next)
                CarPlayScreen.current()?.haloApplyWindowPreferences()
                true
            }
            Action.NONE -> false
        }
    }

    fun resetForTest() {
        lastVolDownMs = 0L
    }
}
