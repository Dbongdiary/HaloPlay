// SPDX-License-Identifier: AGPL-3.0-or-later
// Auto-start on bike ignition/charger power and graceful auto-disconnect on power loss.
package com.shilapi.xcertplay

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log

/** Launches HaloPlay when bike USB/charger power turns on and disconnects cleanly when power cuts off. */
class PowerIgnitionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val ui = context.getSharedPreferences("haloplay_ui", Context.MODE_PRIVATE)
        when (intent.action) {
            Intent.ACTION_POWER_CONNECTED -> {
                cancelPendingDisconnect()
                if (!ui.getBoolean("ignitionAutoStart", false) || CarPlayBackgroundSession.hasSession()) return
                val prefs = context.getSharedPreferences("haloplay_ignition", Context.MODE_PRIVATE)
                val now = SystemClock.elapsedRealtime()
                val previous = prefs.getLong("last_launch_elapsed", 0L)
                if (prefs.contains("last_launch_elapsed") && now >= previous && now - previous < 15_000L) return
                prefs.edit().putLong("last_launch_elapsed", now).commit()
                val launch = Intent(context, HaloPlayActivity::class.java).apply {
                    putExtra(EXTRA_IGNITION_CONNECT, launchToken)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                }
                runCatching { context.startActivity(launch) }
                    .onFailure { Log.w(TAG, "Ignition auto-start failed: ${it.javaClass.simpleName}") }
            }
            Intent.ACTION_POWER_DISCONNECTED -> {
                if (!ui.getBoolean("ignitionAutoStop", false) || !CarPlayBackgroundSession.hasSession()) return
                scheduleDisconnect()
            }
        }
    }

    companion object {
        private const val TAG = "HaloPlayIgnition"
        const val EXTRA_IGNITION_CONNECT = "com.haloplay.receiver.IGNITION_AUTO_CONNECT"
        internal val launchToken: String = java.util.UUID.randomUUID().toString()
        private const val POWER_LOSS_GRACE_MS = 10_000L
        private val main = Handler(Looper.getMainLooper())
        private var pendingDisconnect: Runnable? = null

        private fun cancelPendingDisconnect() {
            pendingDisconnect?.let { main.removeCallbacks(it) }
            pendingDisconnect = null
        }

        private fun scheduleDisconnect() {
            cancelPendingDisconnect()
            val task = Runnable {
                pendingDisconnect = null
                if (CarPlayBackgroundSession.hasSession()) {
                    CarPlayBackgroundSession.stop { PendingReconnect.clear() }
                }
            }
            pendingDisconnect = task
            main.postDelayed(task, POWER_LOSS_GRACE_MS)
        }
    }
}
