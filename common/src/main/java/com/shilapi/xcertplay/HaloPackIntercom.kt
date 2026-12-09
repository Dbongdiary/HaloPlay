// SPDX-License-Identifier: AGPL-3.0-or-later
// Offline Pack Mesh Audio & Intercom over local UDP multicast/broadcast, routed to any Bluetooth helmet headset.
package com.shilapi.xcertplay

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.net.wifi.WifiManager
import android.os.Build
import android.os.SystemClock
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.InetAddress
import java.net.MulticastSocket
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

/** Binary packet framing and VOX energy detector for local Pack Mesh Intercom. */
internal object PackAudioCodec {
    private const val MAGIC_0: Byte = 'H'.code.toByte()
    private const val MAGIC_1: Byte = 'I'.code.toByte()
    const val HEADER_BYTES = 10
    const val SAMPLE_RATE = 16_000
    const val FRAME_SAMPLES = 320 // 20ms at 16kHz
    const val FRAME_BYTES = FRAME_SAMPLES * 2
    const val MULTICAST_GROUP = "239.255.42.99"
    const val PORT = 47921

    data class Packet(val packHash: Int, val senderId: Int, val seq: Int, val pcm: ByteArray)

    fun encode(packHash: Int, senderId: Int, seq: Int, pcm: ByteArray, length: Int = pcm.size): ByteArray {
        val out = ByteArray(HEADER_BYTES + length)
        val buf = ByteBuffer.wrap(out)
        buf.put(MAGIC_0)
        buf.put(MAGIC_1)
        buf.putShort(packHash.toShort())
        buf.putShort(senderId.toShort())
        buf.putInt(seq)
        System.arraycopy(pcm, 0, out, HEADER_BYTES, length)
        return out
    }

    fun decode(raw: ByteArray, length: Int): Packet? {
        if (length <= HEADER_BYTES || raw.size < length) return null
        if (raw[0] != MAGIC_0 || raw[1] != MAGIC_1) return null
        val buf = ByteBuffer.wrap(raw, 2, HEADER_BYTES - 2)
        val packHash = buf.short.toInt() and 0xFFFF
        val senderId = buf.short.toInt() and 0xFFFF
        val seq = buf.int
        val pcm = raw.copyOfRange(HEADER_BYTES, length)
        return Packet(packHash, senderId, seq, pcm)
    }

    /** Simple energy-based Voice Activity Detection (VOX) to suppress wind noise when not speaking. */
    fun isVoiceActive(pcm: ByteArray, length: Int, thresholdAvgAbs: Int = 650): Boolean {
        if (length < 2) return false
        var sum = 0L
        var count = 0
        var i = 0
        while (i + 1 < length) {
            val lo = pcm[i].toInt() and 0xFF
            val hi = pcm[i + 1].toInt()
            val sample = (hi shl 8) or lo
            sum += abs(sample)
            count++
            i += 2
        }
        return count > 0 && (sum / count) >= thresholdAvgAbs
    }
}

/** Shared live Pack Intercom state across HaloPlay UI and handlebar controls. */
internal object HaloPackIntercomState {
    private val listeners = CopyOnWriteArrayList<() -> Unit>()
    private val activeSpeakerTimestamps = ConcurrentHashMap<Int, Long>()

    @Volatile var running: Boolean = false
        private set
    @Volatile var muted: Boolean = false
        private set
    @Volatile var pttPressed: Boolean = false
        private set
    @Volatile var transmitting: Boolean = false
        private set
    @Volatile var btHelmetRouted: Boolean = false
        private set
    @Volatile var status: String = "Off"
        private set

    fun observe(listener: () -> Unit): () -> Unit {
        listeners += listener
        return { listeners.remove(listener) }
    }

    private fun notifyListeners() {
        listeners.forEach { runCatching { it() } }
    }

    fun setState(isRunning: Boolean, text: String, btRouted: Boolean = btHelmetRouted) {
        val changed = running != isRunning || status != text || btHelmetRouted != btRouted
        running = isRunning
        status = text
        btHelmetRouted = btRouted
        if (!isRunning) {
            transmitting = false
            activeSpeakerTimestamps.clear()
        }
        if (changed) notifyListeners()
    }

    fun setMuted(isMuted: Boolean) {
        if (muted == isMuted) return
        muted = isMuted
        if (isMuted) transmitting = false
        notifyListeners()
    }

    fun setPtt(active: Boolean) {
        if (pttPressed == active) return
        pttPressed = active
        notifyListeners()
    }

    fun setTransmitting(active: Boolean) {
        if (transmitting == active) return
        transmitting = active
        notifyListeners()
    }

    fun recordSpeaker(senderId: Int, nowMs: Long = SystemClock.elapsedRealtime()) {
        activeSpeakerTimestamps[senderId] = nowMs
        notifyListeners()
    }

    fun activeSpeakers(nowMs: Long = SystemClock.elapsedRealtime()): Int {
        activeSpeakerTimestamps.entries.removeIf { nowMs - it.value > 1500L }
        return activeSpeakerTimestamps.size
    }

    fun snapshot(context: Context): JSONObject {
        val ui = context.getSharedPreferences("haloplay_ui", Context.MODE_PRIVATE)
        return JSONObject().apply {
            put("running", running)
            put("muted", muted)
            put("ptt", pttPressed)
            put("transmitting", transmitting)
            put("btHelmetRouted", btHelmetRouted)
            put("mode", ui.getString("packIntercomMode", "ptt") ?: "ptt")
            put("activeSpeakers", activeSpeakers())
            put("status", status)
        }
    }

    fun reset() {
        running = false
        muted = false
        pttPressed = false
        transmitting = false
        btHelmetRouted = false
        status = "Off"
        activeSpeakerTimestamps.clear()
    }
}

/**
 * Local-network mesh voice intercom for HaloPlay riders.
 * Routes audio to any connected Bluetooth helmet headset via Android SCO/Communication AudioDevice.
 */
internal class HaloPackIntercomController(private val context: Context) {
    private val ui = context.getSharedPreferences("haloplay_ui", Context.MODE_PRIVATE)
    private val active = AtomicBoolean(false)
    private var socket: MulticastSocket? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private var rxThread: Thread? = null
    private var txThread: Thread? = null
    private var audioRecord: AudioRecord? = null
    private var audioTrack: AudioTrack? = null
    private val ownSenderId: Int = run {
        val existing = ui.getInt("packRiderId", 0)
        if (existing != 0) existing else 101
    }

    @SuppressLint("MissingPermission")
    fun sync() {
        val want = ui.getBoolean("packIntercomEnabled", false)
        if (!want) {
            stop()
            return
        }
        if (active.get()) return
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            HaloPackIntercomState.setState(false, "Microphone permission required")
            return
        }
        active.set(true)
        val btRouted = configureBluetoothHelmetRouting(enable = ui.getBoolean("packIntercomBtSco", true))
        val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        multicastLock = runCatching {
            wifi?.createMulticastLock("haloplay_pack_intercom")?.apply {
                setReferenceCounted(false)
                acquire()
            }
        }.getOrNull()

        val group = runCatching { InetAddress.getByName(PackAudioCodec.MULTICAST_GROUP) }.getOrNull()
        val sock = runCatching {
            MulticastSocket(PackAudioCodec.PORT).apply {
                reuseAddress = true
                timeToLive = 2
                if (group != null) joinGroup(group)
            }
        }.getOrNull()
        if (sock == null || group == null) {
            active.set(false)
            HaloPackIntercomState.setState(false, "Local Wi-Fi audio socket unavailable")
            return
        }
        socket = sock

        val minPlay = AudioTrack.getMinBufferSize(PackAudioCodec.SAMPLE_RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
            .coerceAtLeast(PackAudioCodec.FRAME_BYTES * 2)
        val track = runCatching {
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build(),
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(PackAudioCodec.SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build(),
                )
                .setBufferSizeInBytes(minPlay)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
                .apply { play() }
        }.getOrNull()
        audioTrack = track

        val minRec = AudioRecord.getMinBufferSize(PackAudioCodec.SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            .coerceAtLeast(PackAudioCodec.FRAME_BYTES * 2)
        val recorder = runCatching {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                PackAudioCodec.SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                minRec,
            ).apply { startRecording() }
        }.getOrNull()
        audioRecord = recorder

        HaloPackIntercomState.setState(true, if (btRouted) "Pack intercom · BT helmet" else "Pack intercom · Local", btRouted)

        rxThread = Thread({
            val buf = ByteArray(PackAudioCodec.HEADER_BYTES + PackAudioCodec.FRAME_BYTES + 64)
            val pkt = DatagramPacket(buf, buf.size)
            while (active.get()) {
                try {
                    sock.receive(pkt)
                    val decoded = PackAudioCodec.decode(pkt.data, pkt.length) ?: continue
                    val expectedHash = PackBeaconCodec.packHash(ui.getString("packCode", "HALO1") ?: "HALO1")
                    if (decoded.packHash != expectedHash || decoded.senderId == ownSenderId) continue
                    HaloPackIntercomState.recordSpeaker(decoded.senderId)
                    track?.write(decoded.pcm, 0, decoded.pcm.size)
                } catch (_: Exception) {
                    if (!active.get()) break
                }
            }
        }, "HaloPackIntercomRx").apply { start() }

        txThread = Thread({
            val pcm = ByteArray(PackAudioCodec.FRAME_BYTES)
            var seq = 0
            while (active.get()) {
                val read = runCatching { recorder?.read(pcm, 0, pcm.size) ?: -1 }.getOrDefault(-1)
                if (read <= 0) {
                    try { Thread.sleep(20) } catch (_: InterruptedException) { break }
                    continue
                }
                val mode = ui.getString("packIntercomMode", "ptt") ?: "ptt"
                val shouldSend = !HaloPackIntercomState.muted && when (mode) {
                    "open" -> true
                    "vox" -> PackAudioCodec.isVoiceActive(pcm, read)
                    else -> HaloPackIntercomState.pttPressed
                }
                HaloPackIntercomState.setTransmitting(shouldSend)
                if (shouldSend) {
                    val hash = PackBeaconCodec.packHash(ui.getString("packCode", "HALO1") ?: "HALO1")
                    val framed = PackAudioCodec.encode(hash, ownSenderId, ++seq, pcm, read)
                    runCatching {
                        sock.send(DatagramPacket(framed, framed.size, group, PackAudioCodec.PORT))
                    }
                }
            }
        }, "HaloPackIntercomTx").apply { start() }
    }

    private fun configureBluetoothHelmetRouting(enable: Boolean): Boolean {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return false
        return runCatching {
            if (!enable) {
                if (Build.VERSION.SDK_INT >= 31) am.clearCommunicationDevice()
                else {
                    @Suppress("DEPRECATION")
                    am.stopBluetoothSco()
                    @Suppress("DEPRECATION")
                    am.isBluetoothScoOn = false
                }
                return false
            }
            am.mode = AudioManager.MODE_IN_COMMUNICATION
            if (Build.VERSION.SDK_INT >= 31) {
                val btDevice = am.availableCommunicationDevices.firstOrNull {
                    it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || it.type == AudioDeviceInfo.TYPE_BLE_HEADSET
                }
                if (btDevice != null) am.setCommunicationDevice(btDevice) else false
            } else {
                @Suppress("DEPRECATION")
                am.startBluetoothSco()
                @Suppress("DEPRECATION")
                am.isBluetoothScoOn = true
                true
            }
        }.getOrDefault(false)
    }

    fun stop() {
        if (!active.getAndSet(false)) {
            HaloPackIntercomState.setState(false, "Off", false)
            return
        }
        runCatching { socket?.close() }
        socket = null
        rxThread?.interrupt(); rxThread = null
        txThread?.interrupt(); txThread = null
        runCatching { audioRecord?.stop(); audioRecord?.release() }
        audioRecord = null
        runCatching { audioTrack?.stop(); audioTrack?.release() }
        audioTrack = null
        configureBluetoothHelmetRouting(false)
        runCatching { multicastLock?.release() }
        multicastLock = null
        HaloPackIntercomState.setState(false, "Off", false)
    }
}
