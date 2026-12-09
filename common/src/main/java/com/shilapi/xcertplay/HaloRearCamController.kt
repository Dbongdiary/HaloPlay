// SPDX-License-Identifier: AGPL-3.0-or-later
// Rear-View / Dashcam PiP controller: USB-C UVC camera, phone rear lens, or local Wi-Fi action cam (GoPro/Insta360).
package com.shilapi.xcertplay

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbManager
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.view.Gravity
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.widget.FrameLayout
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URI
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

/** Shared runtime state for Rear-View / Dashcam PiP across HaloPlay screens. */
internal object HaloRearCamState {
    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    @Volatile var pipVisible: Boolean = false
        private set
    @Volatile var recording: Boolean = false
        private set
    @Volatile var recordingStartedMs: Long = 0L
        private set
    @Volatile var usbCameraDetected: Boolean = false
        private set
    @Volatile var statusMessage: String = "Ready"
        private set
    @Volatile var lastClipName: String = ""
        private set

    fun observe(listener: () -> Unit): () -> Unit {
        listeners += listener
        return { listeners.remove(listener) }
    }

    private fun notifyListeners() {
        listeners.forEach { runCatching { it() } }
    }

    fun setPipVisible(visible: Boolean) {
        if (pipVisible == visible) return
        pipVisible = visible
        if (!visible) recording = false
        notifyListeners()
    }

    fun setRecording(active: Boolean, clipName: String? = null) {
        recording = active
        recordingStartedMs = if (active) System.currentTimeMillis() else 0L
        if (!clipName.isNullOrBlank()) lastClipName = clipName
        notifyListeners()
    }

    fun updateStatus(message: String, usbDetected: Boolean = usbCameraDetected) {
        val changed = statusMessage != message || usbCameraDetected != usbDetected
        statusMessage = message
        usbCameraDetected = usbDetected
        if (changed) notifyListeners()
    }

    /** Restricts Wi-Fi action cam URLs to private local-network addresses only (GoPro, Insta360, local RTSP/HTTP). */
    fun isAllowedLocalStreamUrl(raw: String): Boolean {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.length > 256) return false
        val uri = runCatching { URI(trimmed) }.getOrNull() ?: return false
        val scheme = uri.scheme?.lowercase(Locale.US) ?: return false
        if (scheme != "http" && scheme != "https") return false
        val host = uri.host?.lowercase(Locale.US) ?: return false
        if (host == "localhost" || host == "127.0.0.1") return true
        val parts = host.split('.')
        if (parts.size == 4 && parts.all { it.toIntOrNull() in 0..255 }) {
            val a = parts[0].toInt()
            val b = parts[1].toInt()
            return a == 10 || (a == 192 && b == 168) || (a == 172 && b in 16..31) || (a == 169 && b == 254)
        }
        return runCatching {
            val addr = InetAddress.getByName(host)
            addr.isSiteLocalAddress || addr.isLoopbackAddress || addr.isLinkLocalAddress
        }.getOrDefault(false)
    }

    fun snapshot(context: Context): JSONObject {
        val ui = context.getSharedPreferences("haloplay_ui", Context.MODE_PRIVATE)
        val source = ui.getString("rearCamSource", "usb_uvc") ?: "usb_uvc"
        val streamUrl = ui.getString("rearCamUrl", "http://10.5.5.9:8080/live/amba.m3u8") ?: ""
        val elapsedSec = if (recording && recordingStartedMs > 0L) ((System.currentTimeMillis() - recordingStartedMs) / 1000L).toInt().coerceAtLeast(0) else 0
        return JSONObject().apply {
            put("visible", pipVisible)
            put("recording", recording)
            put("recordingSeconds", elapsedSec)
            put("source", source)
            put("streamUrl", streamUrl)
            put("usbDetected", usbCameraDetected)
            put("status", statusMessage)
            put("lastClip", lastClipName)
        }
    }

    fun reset() {
        pipVisible = false
        recording = false
        recordingStartedMs = 0L
        usbCameraDetected = false
        statusMessage = "Ready"
        lastClipName = ""
    }
}

/** Native PiP view hosted inside HaloProjectionChrome for zero-copy Camera2 or local Wi-Fi MJPEG rearview. */
internal class HaloRearCamOverlay(private val context: Context) {
    private val main = Handler(Looper.getMainLooper())
    private val ui = context.getSharedPreferences("haloplay_ui", Context.MODE_PRIVATE)
    private val container = FrameLayout(context).apply {
        visibility = View.GONE
        setBackgroundColor(Color.rgb(8, 18, 30))
        elevation = 12f
        clipToOutline = true
    }
    private val texture = TextureView(context)
    private var cameraThread: HandlerThread? = null
    private var cameraHandler: Handler? = null
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var mediaRecorder: MediaRecorder? = null
    private var wifiThread: Thread? = null
    private val wifiRunning = AtomicBoolean(false)
    private var removeObserver: (() -> Unit)? = null
    private var activeSource: String = ""

    val view: View get() = container

    init {
        val density = context.resources.displayMetrics.density
        val radius = 16f * density
        container.outlineProvider = object : android.view.ViewOutlineProvider() {
            override fun getOutline(v: View, outline: android.graphics.Outline) {
                outline.setRoundRect(0, 0, v.width, v.height, radius)
            }
        }
        container.addView(texture, FrameLayout.LayoutParams(-1, -1))
        texture.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                if (HaloRearCamState.pipVisible) startPreview()
            }
            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) = applyMirrorTransform()
            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                stopPreview()
                return true
            }
            override fun onSurfaceTextureUpdated(st: SurfaceTexture) = Unit
        }
        removeObserver = HaloRearCamState.observe {
            main.post { syncVisibilityAndRecording() }
        }
    }

    fun layoutParams(): FrameLayout.LayoutParams {
        val density = context.resources.displayMetrics.density
        val width = (210 * density).toInt()
        val height = (128 * density).toInt()
        val margin = (14 * density).toInt()
        return FrameLayout.LayoutParams(width, height, Gravity.BOTTOM or Gravity.START).apply {
            leftMargin = margin
            bottomMargin = margin
        }
    }

    fun detectUsbCamera(): Boolean {
        val usb = context.getSystemService(Context.USB_SERVICE) as? UsbManager ?: return false
        val found = runCatching {
            usb.deviceList.values.any { dev ->
                dev.deviceClass == UsbConstants.USB_CLASS_VIDEO ||
                    (0 until dev.interfaceCount).any { idx -> dev.getInterface(idx).interfaceClass == UsbConstants.USB_CLASS_VIDEO }
            }
        }.getOrDefault(false)
        HaloRearCamState.updateStatus(if (found) "USB-C camera detected" else HaloRearCamState.statusMessage, found)
        return found
    }

    private fun syncVisibilityAndRecording() {
        val wantVisible = HaloRearCamState.pipVisible
        container.visibility = if (wantVisible) View.VISIBLE else View.GONE
        if (!wantVisible) {
            stopPreview()
            return
        }
        applyMirrorTransform()
        val source = ui.getString("rearCamSource", "usb_uvc") ?: "usb_uvc"
        if (source != activeSource || (cameraDevice == null && !wifiRunning.get())) {
            stopPreview()
            if (texture.isAvailable) startPreview()
        }
    }

    private fun applyMirrorTransform() {
        val mirror = ui.getBoolean("rearCamMirror", true)
        val matrix = Matrix()
        if (mirror && texture.width > 0) {
            matrix.setScale(-1f, 1f, texture.width / 2f, texture.height / 2f)
        }
        texture.setTransform(matrix)
    }

    @SuppressLint("MissingPermission")
    private fun startPreview() {
        val source = ui.getString("rearCamSource", "usb_uvc") ?: "usb_uvc"
        activeSource = source
        applyMirrorTransform()
        if (source == "wifi_stream") {
            startWifiStream()
            return
        }
        if (context.checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            HaloRearCamState.updateStatus("Camera permission required")
            return
        }
        val manager = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager ?: return
        val cameraId = findCameraId(manager, preferExternal = source == "usb_uvc")
        if (cameraId == null) {
            HaloRearCamState.updateStatus(if (source == "usb_uvc") "No USB-C UVC camera found" else "No rear camera found")
            return
        }
        val thread = HandlerThread("HaloRearCam").apply { start() }
        cameraThread = thread
        val handler = Handler(thread.looper)
        cameraHandler = handler
        runCatching {
            manager.openCamera(cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(device: CameraDevice) {
                    cameraDevice = device
                    startCameraSession(device, withRecording = HaloRearCamState.recording)
                }
                override fun onDisconnected(device: CameraDevice) {
                    device.close()
                    cameraDevice = null
                    HaloRearCamState.updateStatus("Camera disconnected")
                }
                override fun onError(device: CameraDevice, error: Int) {
                    device.close()
                    cameraDevice = null
                    HaloRearCamState.updateStatus("Camera error ($error)")
                }
            }, handler)
        }.onFailure {
            HaloRearCamState.updateStatus("Could not open camera")
        }
    }

    private fun findCameraId(manager: CameraManager, preferExternal: Boolean): String? = runCatching {
        val ids = manager.cameraIdList
        if (preferExternal) {
            ids.firstOrNull { id ->
                manager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_EXTERNAL
            } ?: ids.firstOrNull { id ->
                manager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
            }
        } else {
            ids.firstOrNull { id ->
                manager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
            }
        }
    }.getOrNull()

    private fun startCameraSession(device: CameraDevice, withRecording: Boolean) {
        val st = texture.surfaceTexture ?: return
        st.setDefaultBufferSize(640, 360)
        val previewSurface = Surface(st)
        val surfaces = mutableListOf(previewSurface)
        var recorderSurface: Surface? = null
        if (withRecording) {
            recorderSurface = prepareRecorder()
            if (recorderSurface != null) surfaces += recorderSurface
        }
        runCatching {
            @Suppress("DEPRECATION")
            device.createCaptureSession(surfaces, object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    captureSession = session
                    val req = device.createCaptureRequest(if (recorderSurface != null) CameraDevice.TEMPLATE_RECORD else CameraDevice.TEMPLATE_PREVIEW).apply {
                        addTarget(previewSurface)
                        if (recorderSurface != null) addTarget(recorderSurface)
                    }
                    session.setRepeatingRequest(req.build(), null, cameraHandler)
                    if (recorderSurface != null) runCatching { mediaRecorder?.start() }
                    HaloRearCamState.updateStatus(if (recorderSurface != null) "Recording dashcam" else "Live rear-view")
                }
                override fun onConfigureFailed(session: CameraCaptureSession) {
                    HaloRearCamState.updateStatus("Camera preview failed")
                }
            }, cameraHandler)
        }
    }

    private fun prepareRecorder(): Surface? = runCatching {
        val dir = File(context.filesDir, "dashcam").apply { mkdirs() }
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val clip = File(dir, "haloplay_$stamp.mp4")
        val rec = if (Build.VERSION.SDK_INT >= 31) MediaRecorder(context) else @Suppress("DEPRECATION") MediaRecorder()
        rec.setVideoSource(MediaRecorder.VideoSource.SURFACE)
        rec.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
        rec.setOutputFile(clip.absolutePath)
        rec.setVideoEncodingBitRate(3_000_000)
        rec.setVideoFrameRate(30)
        rec.setVideoSize(640, 360)
        rec.setVideoEncoder(MediaRecorder.VideoEncoder.H264)
        rec.prepare()
        mediaRecorder = rec
        HaloRearCamState.setRecording(true, clip.name)
        rec.surface
    }.getOrNull()

    private fun startWifiStream() {
        val rawUrl = ui.getString("rearCamUrl", "")?.trim().orEmpty()
        if (!HaloRearCamState.isAllowedLocalStreamUrl(rawUrl)) {
            HaloRearCamState.updateStatus("Enter a local Wi-Fi camera URL (e.g. 10.5.5.9)")
            return
        }
        wifiRunning.set(true)
        HaloRearCamState.updateStatus("Connecting Wi-Fi cam…")
        wifiThread = Thread({
            while (wifiRunning.get()) {
                val conn = runCatching {
                    (URL(rawUrl).openConnection() as HttpURLConnection).apply {
                        connectTimeout = 4000
                        readTimeout = 4000
                        connect()
                    }
                }.getOrNull()
                if (conn == null) {
                    HaloRearCamState.updateStatus("Wi-Fi camera unreachable")
                    try { Thread.sleep(1500) } catch (_: InterruptedException) { break }
                    continue
                }
                try {
                    val input = BufferedInputStream(conn.inputStream, 16 * 1024)
                    val frameBuf = ByteArrayOutputStream(32 * 1024)
                    var prev = -1
                    var inJpeg = false
                    while (wifiRunning.get()) {
                        val b = input.read()
                        if (b == -1) break
                        if (!inJpeg) {
                            if (prev == 0xFF && b == 0xD8) {
                                inJpeg = true
                                frameBuf.reset()
                                frameBuf.write(0xFF)
                                frameBuf.write(0xD8)
                            }
                        } else {
                            frameBuf.write(b)
                            if (prev == 0xFF && b == 0xD9) {
                                inJpeg = false
                                val bytes = frameBuf.toByteArray()
                                val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                                if (bmp != null) {
                                    drawBitmapToTexture(bmp)
                                    bmp.recycle()
                                    HaloRearCamState.updateStatus("Live Wi-Fi cam")
                                }
                            }
                        }
                        prev = b
                    }
                } catch (_: Exception) {
                    HaloRearCamState.updateStatus("Wi-Fi cam reconnecting…")
                } finally {
                    conn.disconnect()
                }
                try { Thread.sleep(500) } catch (_: InterruptedException) { break }
            }
        }, "HaloWifiRearCam").apply { start() }
    }

    private fun drawBitmapToTexture(bitmap: Bitmap) {
        val canvas = runCatching { texture.lockCanvas() }.getOrNull() ?: return
        try {
            canvas.drawColor(Color.BLACK)
            val dst = RectF(0f, 0f, canvas.width.toFloat(), canvas.height.toFloat())
            canvas.drawBitmap(bitmap, null, dst, null)
        } finally {
            runCatching { texture.unlockCanvasAndPost(canvas) }
        }
    }

    fun toggleRecord() {
        val next = !HaloRearCamState.recording
        val source = ui.getString("rearCamSource", "usb_uvc") ?: "usb_uvc"
        if (source == "wifi_stream") {
            // Trigger GoPro local Wi-Fi shutter endpoint when connected to a GoPro AP (10.5.5.9).
            val url = ui.getString("rearCamUrl", "") ?: ""
            if (url.contains("10.5.5.9")) {
                Thread {
                    runCatching {
                        val shutter = URL("http://10.5.5.9/gp/gpControl/command/shutter?p=${if (next) 1 else 0}")
                        (shutter.openConnection() as HttpURLConnection).apply {
                            connectTimeout = 2000; readTimeout = 2000; responseCode; disconnect()
                        }
                    }
                }.start()
            }
            HaloRearCamState.setRecording(next)
            return
        }
        HaloRearCamState.setRecording(next)
        if (HaloRearCamState.pipVisible && cameraDevice != null) {
            stopRecorder()
            cameraDevice?.let { startCameraSession(it, withRecording = next) }
        }
    }

    private fun stopRecorder() {
        runCatching { mediaRecorder?.stop() }
        runCatching { mediaRecorder?.reset() }
        runCatching { mediaRecorder?.release() }
        mediaRecorder = null
    }

    fun stopPreview() {
        wifiRunning.set(false)
        wifiThread?.interrupt()
        wifiThread = null
        stopRecorder()
        runCatching { captureSession?.close() }
        captureSession = null
        runCatching { cameraDevice?.close() }
        cameraDevice = null
        runCatching { cameraThread?.quitSafely() }
        cameraThread = null
        cameraHandler = null
        activeSource = ""
    }

    fun onDestroy() {
        removeObserver?.invoke()
        removeObserver = null
        stopPreview()
    }
}
