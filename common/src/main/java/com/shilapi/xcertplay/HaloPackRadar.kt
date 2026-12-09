// SPDX-License-Identifier: AGPL-3.0-or-later
// Offline BLE Pack Radar for motorcycle group rides (zero cell signal or internet required).
package com.shilapi.xcertplay

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject
import java.nio.ByteBuffer
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/** Encodes/decodes 16-byte BLE manufacturer payloads for HaloPlay group-ride beacons. */
internal object PackBeaconCodec {
    const val COMPANY_ID = 0xFFFF
    private const val MAGIC_0: Byte = 'H'.code.toByte()
    private const val MAGIC_1: Byte = 'P'.code.toByte()
    const val FLAG_INTERCOM = 1
    const val FLAG_CRASH_ALERT = 2
    const val FLAG_STOPPED = 4

    data class Beacon(
        val packHash: Int,
        val riderId: Int,
        val speedKmh: Int,
        val flags: Int,
        val lat: Double?,
        val lon: Double?,
    )

    fun packHash(code: String): Int {
        val clean = code.trim().uppercase(Locale.US)
        if (clean.isEmpty()) return 0
        var h = 0x811C
        clean.forEach { ch -> h = ((h xor ch.code) * 16777619) and 0xFFFF }
        return if (h == 0) 1 else h
    }

    fun encode(beacon: Beacon): ByteArray {
        val buf = ByteBuffer.allocate(16)
        buf.put(MAGIC_0)
        buf.put(MAGIC_1)
        buf.putShort(beacon.packHash.toShort())
        buf.putShort(beacon.riderId.toShort())
        buf.put(beacon.speedKmh.coerceIn(0, 255).toByte())
        buf.put((beacon.flags and 0xFF).toByte())
        val latInt = if (beacon.lat != null && beacon.lon != null) (beacon.lat * 1e5).roundToInt() else Int.MIN_VALUE
        val lonInt = if (beacon.lat != null && beacon.lon != null) (beacon.lon * 1e5).roundToInt() else Int.MIN_VALUE
        buf.putInt(latInt)
        buf.putInt(lonInt)
        return buf.array()
    }

    fun decode(bytes: ByteArray?): Beacon? {
        if (bytes == null || bytes.size < 16) return null
        if (bytes[0] != MAGIC_0 || bytes[1] != MAGIC_1) return null
        val buf = ByteBuffer.wrap(bytes)
        buf.position(2)
        val packHash = buf.short.toInt() and 0xFFFF
        val riderId = buf.short.toInt() and 0xFFFF
        val speed = buf.get().toInt() and 0xFF
        val flags = buf.get().toInt() and 0xFF
        val latInt = buf.int
        val lonInt = buf.int
        val hasGps = latInt != Int.MIN_VALUE && lonInt != Int.MIN_VALUE
        return Beacon(
            packHash = packHash,
            riderId = riderId,
            speedKmh = speed,
            flags = flags,
            lat = if (hasGps) latInt / 1e5 else null,
            lon = if (hasGps) lonInt / 1e5 else null,
        )
    }

    fun estimateDistanceMeters(
        ownLat: Double?,
        ownLon: Double?,
        peerLat: Double?,
        peerLon: Double?,
        rssi: Int,
    ): Int {
        if (ownLat != null && ownLon != null && peerLat != null && peerLon != null) {
            val r = 6371000.0
            val dLat = Math.toRadians(peerLat - ownLat)
            val dLon = Math.toRadians(peerLon - ownLon)
            val a = sin(dLat / 2).pow(2) + cos(Math.toRadians(ownLat)) * cos(Math.toRadians(peerLat)) * sin(dLon / 2).pow(2)
            return (2 * r * asin(sqrt(a.coerceIn(0.0, 1.0)))).roundToInt().coerceAtLeast(1)
        }
        // Fallback BLE RSSI path-loss estimate when inside a tunnel or canyon without GPS lock.
        val txPower = -59.0
        val ratio = (txPower - rssi.coerceIn(-105, -35)) / (10.0 * 2.4)
        return 10.0.pow(ratio).roundToInt().coerceIn(2, 300)
    }

    fun relativePosition(ownLat: Double?, ownLon: Double?, ownBearingDeg: Float?, peerLat: Double?, peerLon: Double?): String {
        if (ownLat == null || ownLon == null || ownBearingDeg == null || peerLat == null || peerLon == null) return "nearby"
        val y = sin(Math.toRadians(peerLon - ownLon)) * cos(Math.toRadians(peerLat))
        val x = cos(Math.toRadians(ownLat)) * sin(Math.toRadians(peerLat)) -
            sin(Math.toRadians(ownLat)) * cos(Math.toRadians(peerLat)) * cos(Math.toRadians(peerLon - ownLon))
        val bearingToPeer = (Math.toDegrees(atan2(y, x)) + 360.0) % 360.0
        val diff = ((bearingToPeer - ownBearingDeg + 540.0) % 360.0) - 180.0
        return when {
            diff in -65.0..65.0 -> "ahead"
            diff <= -115.0 || diff >= 115.0 -> "behind"
            else -> "nearby"
        }
    }
}

/** Shared live Pack Radar state for the CarPlay HUD and Settings UI. */
internal object HaloPackRadarState {
    private val listeners = CopyOnWriteArrayList<() -> Unit>()
    private val peers = ConcurrentHashMap<Int, PeerEntry>()
    private const val PEER_TTL_MS = 15_000L

    data class PeerEntry(
        val riderId: Int,
        val distanceMeters: Int,
        val position: String, // ahead | behind | nearby
        val speedKmh: Int,
        val intercomActive: Boolean,
        val crashAlert: Boolean,
        val lastSeenMs: Long,
    )

    @Volatile var active: Boolean = false
        private set
    @Volatile var status: String = "Off"
        private set
    @Volatile var ownBearingDeg: Float? = null

    fun observe(listener: () -> Unit): () -> Unit {
        listeners += listener
        return { listeners.remove(listener) }
    }

    private fun notifyListeners() {
        listeners.forEach { runCatching { it() } }
    }

    fun setStatus(isActive: Boolean, text: String) {
        if (active == isActive && status == text) return
        active = isActive
        status = text
        notifyListeners()
    }

    fun recordPeer(entry: PeerEntry) {
        peers[entry.riderId] = entry
        pruneExpired(entry.lastSeenMs)
        notifyListeners()
    }

    fun pruneExpired(nowMs: Long = SystemClock.elapsedRealtime()) {
        val before = peers.size
        peers.entries.removeIf { nowMs - it.value.lastSeenMs > PEER_TTL_MS }
        if (peers.size != before) notifyListeners()
    }

    fun snapshot(context: Context, nowMs: Long = SystemClock.elapsedRealtime()): JSONObject {
        pruneExpired(nowMs)
        val ui = context.getSharedPreferences("haloplay_ui", Context.MODE_PRIVATE)
        val packCode = ui.getString("packCode", "HALO1") ?: "HALO1"
        val list = peers.values.sortedBy { it.distanceMeters }
        val behindCount = list.count { it.position == "behind" }
        val aheadCount = list.count { it.position == "ahead" }
        val maxSpread = list.maxOfOrNull { it.distanceMeters } ?: 0
        val crashPeer = list.any { it.crashAlert }
        val peersJson = JSONArray().apply {
            list.forEach { p ->
                put(JSONObject().apply {
                    put("id", p.riderId)
                    put("distanceMeters", p.distanceMeters)
                    put("position", p.position)
                    put("speedKmh", p.speedKmh)
                    put("intercom", p.intercomActive)
                    put("crashAlert", p.crashAlert)
                })
            }
        }
        return JSONObject().apply {
            put("active", active)
            put("status", status)
            put("packCode", packCode)
            put("peerCount", list.size)
            put("behindCount", behindCount)
            put("aheadCount", aheadCount)
            put("spreadMeters", maxSpread)
            put("peerCrashAlert", crashPeer)
            put("peers", peersJson)
        }
    }

    fun reset() {
        active = false
        status = "Off"
        ownBearingDeg = null
        peers.clear()
    }
}

/** Manages offline BLE advertising and scanning between bikes running HaloPlay. */
internal class HaloPackRadarController(private val context: Context) {
    private val main = Handler(Looper.getMainLooper())
    private val ui = context.getSharedPreferences("haloplay_ui", Context.MODE_PRIVATE)
    private var advertiser: BluetoothLeAdvertiser? = null
    private var scanner: BluetoothLeScanner? = null
    private var started = false
    private val ownRiderId: Int = run {
        val existing = ui.getInt("packRiderId", 0)
        if (existing != 0) existing
        else ((System.currentTimeMillis() xor android.os.Build.MODEL.hashCode().toLong()).toInt() and 0xFFFF).coerceAtLeast(1)
            .also { ui.edit().putInt("packRiderId", it).apply() }
    }

    private val advertiseCallback = object : AdvertiseCallback() {
        override fun onStartSuccess(settingsInEffect: AdvertiseSettings?) {
            HaloPackRadarState.setStatus(true, "Broadcasting BLE beacon")
        }
        override fun onStartFailure(errorCode: Int) {
            HaloPackRadarState.setStatus(true, "Scanning pack (BLE advertise unavailable)")
        }
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val data = result.scanRecord?.getManufacturerSpecificData(PackBeaconCodec.COMPANY_ID) ?: return
            val beacon = PackBeaconCodec.decode(data) ?: return
            val expectedHash = PackBeaconCodec.packHash(ui.getString("packCode", "HALO1") ?: "HALO1")
            if (beacon.packHash != expectedHash || beacon.riderId == ownRiderId) return
            val dist = PackBeaconCodec.estimateDistanceMeters(
                HaloBikerState.lastLat, HaloBikerState.lastLon, beacon.lat, beacon.lon, result.rssi,
            )
            val pos = PackBeaconCodec.relativePosition(
                HaloBikerState.lastLat, HaloBikerState.lastLon, HaloPackRadarState.ownBearingDeg, beacon.lat, beacon.lon,
            )
            HaloPackRadarState.recordPeer(
                HaloPackRadarState.PeerEntry(
                    riderId = beacon.riderId,
                    distanceMeters = dist,
                    position = pos,
                    speedKmh = beacon.speedKmh,
                    intercomActive = (beacon.flags and PackBeaconCodec.FLAG_INTERCOM) != 0,
                    crashAlert = (beacon.flags and PackBeaconCodec.FLAG_CRASH_ALERT) != 0,
                    lastSeenMs = SystemClock.elapsedRealtime(),
                ),
            )
        }
    }

    private val refreshBeaconTask = object : Runnable {
        override fun run() {
            if (!started) return
            restartAdvertisingPayload()
            HaloPackRadarState.pruneExpired()
            main.postDelayed(this, 4_000L)
        }
    }

    @SuppressLint("MissingPermission")
    fun sync() {
        val want = ui.getBoolean("packRadarEnabled", false)
        if (!want) {
            stop()
            return
        }
        if (started) return
        if (!hasBlePermissions()) {
            HaloPackRadarState.setStatus(false, "Bluetooth permissions required")
            return
        }
        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
        if (adapter == null || !adapter.isEnabled) {
            HaloPackRadarState.setStatus(false, "Enable Bluetooth for Pack Radar")
            return
        }
        started = true
        advertiser = adapter.bluetoothLeAdvertiser
        scanner = adapter.bluetoothLeScanner
        val filter = ScanFilter.Builder().setManufacturerData(PackBeaconCodec.COMPANY_ID, byteArrayOf('H'.code.toByte(), 'P'.code.toByte())).build()
        val scanSettings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        runCatching { scanner?.startScan(listOf(filter), scanSettings, scanCallback) }
        HaloPackRadarState.setStatus(true, "Scanning pack…")
        main.post(refreshBeaconTask)
    }

    @SuppressLint("MissingPermission")
    private fun restartAdvertisingPayload() {
        val adv = advertiser ?: return
        val packHash = PackBeaconCodec.packHash(ui.getString("packCode", "HALO1") ?: "HALO1")
        var flags = 0
        if (HaloPackIntercomState.transmitting) flags = flags or PackBeaconCodec.FLAG_INTERCOM
        if (HaloBikerState.crashState != "idle") flags = flags or PackBeaconCodec.FLAG_CRASH_ALERT
        if (HaloBikerState.hasGpsSpeed && HaloBikerState.speedKmh < 3) flags = flags or PackBeaconCodec.FLAG_STOPPED
        val payload = PackBeaconCodec.encode(
            PackBeaconCodec.Beacon(
                packHash = packHash,
                riderId = ownRiderId,
                speedKmh = HaloBikerState.speedKmh,
                flags = flags,
                lat = HaloBikerState.lastLat,
                lon = HaloBikerState.lastLon,
            ),
        )
        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_BALANCED)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
            .setConnectable(false)
            .build()
        val data = AdvertiseData.Builder()
            .addManufacturerData(PackBeaconCodec.COMPANY_ID, payload)
            .setIncludeDeviceName(false)
            .build()
        runCatching { adv.stopAdvertising(advertiseCallback) }
        runCatching { adv.startAdvertising(settings, data, advertiseCallback) }
    }

    @SuppressLint("MissingPermission")
    fun stop() {
        if (!started) {
            HaloPackRadarState.setStatus(false, "Off")
            return
        }
        started = false
        main.removeCallbacks(refreshBeaconTask)
        runCatching { advertiser?.stopAdvertising(advertiseCallback) }
        runCatching { scanner?.stopScan(scanCallback) }
        advertiser = null
        scanner = null
        HaloPackRadarState.setStatus(false, "Off")
    }

    private fun hasBlePermissions(): Boolean {
        if (Build.VERSION.SDK_INT >= 31) {
            val scan = context.checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED
            val adv = context.checkSelfPermission(Manifest.permission.BLUETOOTH_ADVERTISE) == PackageManager.PERMISSION_GRANTED
            return scan && adv
        }
        return context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
    }
}
