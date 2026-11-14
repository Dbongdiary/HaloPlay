package com.shilapi.xcertplay.airplay

import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE)
class AirPlayEventPeerTest {
    @org.junit.Before fun needsIpv6Loopback() {
        org.junit.Assume.assumeTrue("no IPv6 loopback", runCatching {
            java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("::1")).use { true }
        }.getOrDefault(false))
    }

    private val logs = CopyOnWriteArrayList<String>()

    private fun openEvent(session: AirPlaySession): Int {
        val method = AirPlaySession::class.java.getDeclaredMethod("openEvent")
        method.isAccessible = true
        return method.invoke(session) as Int
    }

    /** A session whose control peer is 127.0.0.1. */
    private fun withSession(block: (AirPlaySession) -> Unit) {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { control ->
            val client = Socket(InetAddress.getByName("127.0.0.1"), control.localPort)
            val accepted = control.accept()
            val session = AirPlaySession(
                socket = client,
                config = AirPlayConfig(
                    deviceName = "test",
                    deviceId = "02:00:00:00:00:02",
                    btMac = "02:00:00:00:00:01",
                    sourceVersion = "1.0",
                    main = AirPlayDisplayConfig(widthPixels = 800, heightPixels = 480),
                ),
                identity = AirPlayIdentity.generate(),
                pairings = PairingStore(),
                mfi = null,
                listener = object : AirPlaySessionListener {
                    override fun onDebugLog(message: String) { logs += message }
                },
                media = object : AirPlayMediaHandler {},
            )
            try { block(session) } finally { session.close(); accepted.close() }
        }
    }

    @Test
    fun aStrangerCannotTakeTheEventSlot() = withSession { session ->
        val port = openEvent(session)
        Socket(InetAddress.getByName("::1"), port).use { stranger ->
            stranger.soTimeout = 2_000
            // A different peer must actually be closed, not merely omitted from redacted logs.
            try {
                assertEquals("stranger connection was left open", -1, stranger.getInputStream().read())
            } catch (_: java.net.SocketException) {
                // A reset is also a closed rejected connection; a timeout still fails this test.
            }
        }
        assertTrue("stranger was not rejected: $logs", logs.any {
            it.contains("event rejected sender outside the control session")
        })
        assertEquals("stranger was accepted: $logs", 0, logs.count { it.contains("event connection accepted") })
        try {
            Socket(InetAddress.getByName("127.0.0.1"), port).use { Thread.sleep(500) }
        } catch (error: java.net.ConnectException) {
            fail("control peer could not connect after a stranger took the slot: $error")
        }
        assertEquals("exactly the control peer must be accepted: $logs", 1,
            logs.count { it.contains("event connection accepted") })
        assertTrue("phone address leaked into diagnostics", logs.none {
            it.contains("127.0.0.1") || it.contains("0:0:0:0:0:0:0:1")
        })
    }

    @Test
    fun theControlPeerIsAccepted() = withSession { session ->
        val port = openEvent(session)
        Socket(InetAddress.getByName("127.0.0.1"), port).use { Thread.sleep(500) }
        assertEquals("control peer was not accepted: $logs", 1,
            logs.count { it.contains("event connection accepted") })
        assertTrue("phone address leaked into diagnostics", logs.none { it.contains("127.0.0.1") })
    }
}
