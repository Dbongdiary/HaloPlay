package com.shilapi.xcertplay

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.Bitmap
import android.graphics.Rect
import android.net.Uri
import android.view.MotionEvent
import android.webkit.WebMessage
import android.webkit.WebMessagePort
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import org.json.JSONObject
import java.io.ByteArrayInputStream
import kotlin.math.roundToInt

/** Offline APK interface. Only public ui/ assets can be read; no JavaScript object reflection bridge. */
@SuppressLint("SetJavaScriptEnabled")
internal class HaloWebView(context: Context) : WebView(context) {
    var onCommand: ((String, JSONObject, (JSONObject) -> Unit) -> Unit)? = null
    var onViewport: ((Rect?) -> Unit)? = null
    var touchAperture: Rect? = null
    var interactiveRegions: List<Rect> = emptyList()
    private var passGesture = false
    private var port: WebMessagePort? = null
    private var closed = false
    private var generation = 0L
    private var route = "home"
    val bridgeReady: Boolean get() = !closed && port != null

    init {
        setBackgroundColor(Color.TRANSPARENT)
        isVerticalScrollBarEnabled = false
        isHorizontalScrollBarEnabled = false
        overScrollMode = OVER_SCROLL_NEVER
        settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = false
            allowFileAccess = false
            allowContentAccess = false
            @Suppress("DEPRECATION")
            allowFileAccessFromFileURLs = false
            @Suppress("DEPRECATION")
            allowUniversalAccessFromFileURLs = false
            blockNetworkLoads = true
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            javaScriptCanOpenWindowsAutomatically = false
            setSupportMultipleWindows(false)
            mediaPlaybackRequiresUserGesture = true
            cacheMode = WebSettings.LOAD_NO_CACHE
            textZoom = (resources.configuration.fontScale * 100).roundToInt().coerceIn(100, 180)
        }
        webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
                generation++
                port?.close(); port = null
                touchAperture = null
                interactiveRegions = emptyList()
                onViewport?.invoke(null)
            }
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
                !HaloUiAssetPolicy.isMainPage(request.url.toString())

            @Deprecated("Compatibility callback")
            override fun shouldOverrideUrlLoading(view: WebView, url: String): Boolean =
                !HaloUiAssetPolicy.isMainPage(url)

            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse {
                val asset = HaloUiAssetPolicy.asset(request.url.toString())
                if (request.method != "GET" || asset == null) return denied()
                return try {
                    val mime = when (asset.substringAfterLast('.')) {
                        "html" -> "text/html"; "css" -> "text/css"; "js" -> "application/javascript"
                        "svg" -> "image/svg+xml"; "png" -> "image/png"; "jpg", "jpeg" -> "image/jpeg"
                        "webp" -> "image/webp"; "woff2" -> "font/woff2"; "woff" -> "font/woff"
                        else -> return denied()
                    }
                    WebResourceResponse(mime, "UTF-8", 200, "OK", mapOf(
                        "Content-Security-Policy" to "default-src 'none'; script-src 'self'; style-src 'self' 'unsafe-inline'; img-src 'self' data:; font-src 'self'; connect-src 'none'; frame-src 'none'; object-src 'none'; base-uri 'none'; form-action 'none'",
                        "X-Content-Type-Options" to "nosniff", "Cache-Control" to "no-store"
                    ), context.assets.open(asset))
                } catch (_: Exception) { denied() }
            }

            override fun onPageFinished(view: WebView, url: String) {
                if (closed || port != null || !HaloUiAssetPolicy.isMainPage(url)) return
                val channel = createWebMessageChannel()
                port = channel[0]
                val pageGeneration = generation
                channel[0].setWebMessageCallback(object : WebMessagePort.WebMessageCallback() {
                    override fun onMessage(port: WebMessagePort, message: WebMessage) {
                        if (!closed && pageGeneration == generation && this@HaloWebView.port === port)
                            receive(message.data ?: "", pageGeneration)
                    }
                })
                postWebMessage(WebMessage("haloplay.bridge.v1", arrayOf(channel[1])), Uri.parse(HaloUiAssetPolicy.ORIGIN))
            }
        }
    }

    fun loadUi(route: String) {
        generation++
        port?.close(); port = null
        this.route = safeRoute(route)
        loadUrl("${HaloUiAssetPolicy.ORIGIN}/ui/index.html#${this.route}")
    }

    fun navigate(route: String) {
        this.route = safeRoute(route)
        if (port == null) loadUi(this.route)
        else emit(JSONObject().put("type", "navigate").put("route", this.route))
    }

    fun emit(envelope: JSONObject) {
        val target = port ?: return
        val pageGeneration = generation
        val message = envelope.toString()
        if (!closed) post {
            if (!closed && generation == pageGeneration && port === target)
                runCatching { target.postMessage(WebMessage(message)) }
        }
    }

    fun closeBridge() {
        closed = true
        generation++
        port?.close(); port = null
        onCommand = null; onViewport = null; touchAperture = null; interactiveRegions = emptyList()
        stopLoading()
    }

    private fun receive(raw: String, pageGeneration: Long) {
        if (raw.length > 32_768) return
        val request = runCatching { JSONObject(raw) }.getOrNull() ?: return
        val id = request.optString("id")
        val action = request.optString("action")
        if (!id.matches(Regex("[A-Za-z0-9_.:-]{1,80}")) || !action.matches(Regex("[A-Za-z][A-Za-z0-9_.]{0,63}"))) return
        val payload = request.optJSONObject("payload") ?: JSONObject()
        val reply: (JSONObject) -> Unit = { result ->
            if (!closed && pageGeneration == generation) emit(result.put("id", id))
        }
        if (action == "viewport") {
            val rect = viewport(payload)
            interactiveRegions = if (rect != null) overlayRects(payload) else emptyList()
            onViewport?.invoke(rect)
            reply(JSONObject().put("ok", true).put("result", JSONObject()))
        } else {
            val handler = onCommand
            if (handler == null) reply(error("not_ready", "HaloPlay is starting."))
            else try { handler(action, payload, reply) }
            catch (_: Exception) { reply(error("action_failed", "That action could not be completed. Please try again.")) }
        }
    }

    private fun viewport(payload: JSONObject): Rect? {
        if (!payload.optBoolean("visible", false)) return null
        val values = listOf("x", "y", "width", "height", "viewportWidth", "viewportHeight").map { payload.optDouble(it, Double.NaN) }
        if (values.any { !it.isFinite() }) return null
        val x = values[0]; val y = values[1]; val w = values[2]; val h = values[3]
        val vw = values[4]; val vh = values[5]
        if (vw !in 1.0..10000.0 || vh !in 1.0..10000.0 || w < 1 || h < 1 || x < 0 || y < 0 || x + w > vw + 1 || y + h > vh + 1 || width <= 0 || height <= 0) return null
        return Rect((x * width / vw).roundToInt(), (y * height / vh).roundToInt(),
            ((x + w) * width / vw).roundToInt().coerceAtMost(width),
            ((y + h) * height / vh).roundToInt().coerceAtMost(height))
    }

    private fun overlayRects(payload: JSONObject): List<Rect> {
        val array = payload.optJSONArray("overlayRects") ?: return emptyList()
        val vw = payload.optDouble("viewportWidth", Double.NaN)
        val vh = payload.optDouble("viewportHeight", Double.NaN)
        if (!vw.isFinite() || !vh.isFinite() || vw !in 1.0..10000.0 || vh !in 1.0..10000.0 || width <= 0 || height <= 0) return emptyList()
        val rects = ArrayList<Rect>(minOf(array.length(), 8))
        for (i in 0 until minOf(array.length(), 8)) {
            val item = array.optJSONObject(i) ?: continue
            val x = item.optDouble("x", Double.NaN); val y = item.optDouble("y", Double.NaN)
            val w = item.optDouble("width", Double.NaN); val h = item.optDouble("height", Double.NaN)
            if (!x.isFinite() || !y.isFinite() || !w.isFinite() || !h.isFinite() || w < 1 || h < 1) continue
            val left = (x * width / vw).roundToInt().coerceIn(0, width)
            val top = (y * height / vh).roundToInt().coerceIn(0, height)
            val right = ((x + w) * width / vw).roundToInt().coerceIn(left, width)
            val bottom = ((y + h) * height / vh).roundToInt().coerceIn(top, height)
            if (right > left && bottom > top) rects += Rect(left, top, right, bottom)
        }
        return rects
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            val x = event.x.toInt(); val y = event.y.toInt()
            passGesture = !HaloBikerState.rainLockActive &&
                touchAperture?.contains(x, y) == true &&
                interactiveRegions.none { it.contains(x, y) }
        }
        val pass = passGesture
        if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) passGesture = false
        return if (pass) false else super.dispatchTouchEvent(event)
    }

    private fun safeRoute(route: String) = route.takeIf { it in setOf("home", "carplay", "settings", "device", "help", "setup", "picture") } ?: "home"
    private fun error(code: String, message: String) = JSONObject().put("ok", false).put("error", JSONObject().put("code", code).put("message", message))
    private fun denied() = WebResourceResponse("text/plain", "UTF-8", 403, "Forbidden", mapOf("Cache-Control" to "no-store"), ByteArrayInputStream(ByteArray(0)))
}

internal object HaloUiAssetPolicy {
    const val ORIGIN = "https://haloplay.local"
    fun asset(url: String): String? {
        val uri = runCatching { java.net.URI(url) }.getOrNull() ?: return null
        if (uri.scheme != "https" || uri.host != "haloplay.local" || uri.port != -1 || uri.rawUserInfo != null || uri.rawQuery != null) return null
        val path = uri.rawPath ?: return null
        if (!path.matches(Regex("/ui/[A-Za-z0-9_./-]+")) || path.split('/').any { it == "." || it == ".." }) return null
        if (path.substringAfterLast('.') !in setOf("html", "css", "js", "svg", "png", "jpg", "jpeg", "webp", "woff", "woff2")) return null
        return path.removePrefix("/")
    }
    fun isMainPage(url: String) = asset(url) == "ui/index.html"
}
