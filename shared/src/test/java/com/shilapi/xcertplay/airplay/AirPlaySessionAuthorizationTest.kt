package com.shilapi.xcertplay.airplay

import java.net.Socket
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A reachable TCP listener must not make an unverified peer a media/session controller. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class AirPlaySessionAuthorizationTest {
    private class Fixture : AutoCloseable {
        val pairings = PairingStore()
        val calls = mutableListOf<String>()
        val socket = Socket()
        val session = AirPlaySession(socket,
            AirPlayConfig("test", "02:00:00:00:00:02", "02:00:00:00:00:01", "1.0",
                main = AirPlayDisplayConfig(800, 480), mainBufferedAudio = true),
            AirPlayIdentity.generate(), pairings, null,
            object : AirPlaySessionListener {
                override fun onSessionActive(session: AirPlaySession) { calls += "active" }
                override fun onCommand(session: AirPlaySession, type: String, params: Map<String, Any?>) { calls += "command:$type" }
                override val wantsTrace = false
            },
            object : AirPlayMediaHandler {
                override fun onScreen(session: AirPlaySession, type: Int, stream: Map<String, Any?>): Int {
                    calls += "screen:$type"; return 12345
                }
                override fun onBufferedAudioControl(session: AirPlaySession, method: String, body: Map<String, Any?>): Map<String, Any?>? {
                    calls += method; return null
                }
                override fun onFeedback(session: AirPlaySession): Map<String, Any?>? { calls += "feedback"; return null }
                override fun onTeardown(session: AirPlaySession, type: Int) { calls += "teardown:$type" }
            })
        fun request(method: String, path: String = "rtsp://test", value: Map<String, Any?> = emptyMap()) =
            AirPlaySessionTestPairing.request(session, method, path, BplistCodec.encode(value))
        override fun close() = session.close()
    }

    @Test fun unverifiedSessionControlsAreDeniedBeforeAnyMediaOrLifecycleCallback() {
        Fixture().use { f ->
            val methods = listOf("SETUP", "SET_PARAMETER", "RECORD", "TEARDOWN",
                "SETRATE", "SETRATEANCHORTIME", "GETANCHOR", "FLUSHBUFFERED")
            methods.forEach { method -> assertEquals(method, 401, f.request(method).status) }
            for (path in listOf("/command", "/feedback", "/nested/command")) {
                assertEquals(path, 401, f.request("POST", path, mapOf("type" to "requestUI")).status)
            }
            assertTrue(f.calls.toString(), f.calls.isEmpty())
            assertTrue(f.session.activeStreams.isEmpty())
        }
    }

    @Test fun discoveryAndPairVerifyHandshakeRemainAvailableBeforeAuthorization() {
        Fixture().use { f ->
            assertEquals(200, f.request("GET", "/info").status ?: 200)
            val m1 = Tlv8Codec.encode(listOf(Tlv8Item(6, byteArrayOf(1)),
                Tlv8Item(3, AirPlayCrypto.x25519Generate().publicKey)))
            val response = AirPlaySessionTestPairing.request(f.session, "POST", "/pair-verify", m1)
            assertEquals(2, Tlv8Codec.decode(response.body).getValue(6).single().toInt())
            assertFalse(f.session.pairVerify.isVerified)
            assertEquals(401, f.request("RECORD").status)
            assertTrue(f.calls.isEmpty())
        }
    }

    @Test fun anUnknownControllerKeyCannotAuthorizeSessionCommands() {
        Fixture().use { f ->
            assertFalse(AirPlaySessionTestPairing.verify(f.session, f.pairings, saved = false))
            assertEquals(401, f.request("RECORD").status)
            assertEquals(401, f.request("POST", "/command", mapOf("type" to "requestUI")).status)
            assertTrue(f.calls.isEmpty())
        }
    }

    @Test fun genuineStoredKeyProofAllowsTheExistingSessionAndMediaHandlers() {
        Fixture().use { f ->
            assertTrue(AirPlaySessionTestPairing.verify(f.session, f.pairings))
            assertEquals(200, f.request("RECORD").status)
            assertEquals(200, f.request("SETUP", value = mapOf("streams" to listOf(mapOf("type" to 110)))).status ?: 200)
            assertEquals(200, f.request("POST", "/command", mapOf("type" to "requestUI")).status ?: 200)
            assertEquals(200, f.request("GETANCHOR").status ?: 200)
            assertEquals(200, f.request("POST", "/feedback").status ?: 200)
            assertEquals(200, f.request("TEARDOWN", value = mapOf("streams" to listOf(mapOf("type" to 110)))).status ?: 200)
            assertEquals(listOf("active", "screen:110", "command:requestUI", "GETANCHOR", "feedback", "teardown:110"), f.calls)
        }
    }

    @Test fun onlySuccessfulControllerProofRemovesTheHandshakeIdleTimeout() {
        Fixture().use { f ->
            f.socket.soTimeout = 60_000
            assertFalse(AirPlaySessionTestPairing.verify(f.session, f.pairings, saved = false))
            assertEquals(60_000, f.socket.soTimeout)
            assertTrue(AirPlaySessionTestPairing.verify(f.session, f.pairings))
            assertEquals("A legitimately idle authenticated CarPlay screen must not time out", 0, f.socket.soTimeout)
        }
    }
}
