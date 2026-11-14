package com.shilapi.xcertplay

import android.os.Handler
import android.os.Looper
import org.json.JSONObject
import java.util.concurrent.CopyOnWriteArraySet

/** Display state only. Authentication, addresses and protocol payloads never enter the UI bridge. */
internal object HaloSessionState {
    private val handler = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArraySet<() -> Unit>()
    private var phase = "idle"
    private var videoReady = false
    private var pictureAvailable = false
    private var lastError: String? = null

    @Synchronized fun snapshot(): JSONObject = JSONObject()
        .put("phase", phase).put("videoReady", videoReady)
        .put("pictureAvailable", pictureAvailable).put("lastError", lastError ?: JSONObject.NULL)

    fun update(phase: String? = null, videoReady: Boolean? = null,
               pictureAvailable: Boolean? = null, lastError: String? = null, clearError: Boolean = false) {
        val changed = synchronized(this) {
            val before = snapshot().toString()
            phase?.let { this.phase = it }
            videoReady?.let { this.videoReady = it }
            pictureAvailable?.let { this.pictureAvailable = it }
            if (clearError) this.lastError = null
            lastError?.let { this.lastError = it.take(300) }
            before != snapshot().toString()
        }
        if (changed) handler.post { listeners.forEach { it() } }
    }

    fun reset() = update("idle", false, false, clearError = true)
    fun observe(listener: () -> Unit): () -> Unit {
        listeners.add(listener)
        return { listeners.remove(listener); Unit }
    }
}
