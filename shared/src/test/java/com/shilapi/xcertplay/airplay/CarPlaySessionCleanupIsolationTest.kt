package com.shilapi.xcertplay.airplay

import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE)
class CarPlaySessionCleanupIsolationTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun closingAnUnverifiedConnectionPreservesLiveAudioMicrophoneAndCaptureUntilOwnerCloses() {
        val microphoneStarted = CountDownLatch(1)
        val engine = CarPlayMediaEngine(object : MediaSink {
            override fun onMicrophoneStarted(id: AudioStreamId, config: MicrophoneConfig) {
                microphoneStarted.countDown()
            }
        }, microphoneEnabled = true, audioCaptureDirectory = temporary.newFolder("capture"))
        val trusted = session(engine, verified = true)
        val unverified = session(engine, verified = false)
        try {
            val setup = mapOf("streams" to listOf(mapOf(
                "type" to 100, "audioType" to "speechrecognition", "audioFormat" to 0x8000L,
                "streamConnectionID" to 42L, "dataPort" to 12345,
            )))
            val response = AirPlaySessionTestPairing.request(trusted, "SETUP", "rtsp://test", BplistCodec.encode(setup))
            assertEquals(200, response.status ?: 200)
            val key = CarPlayMediaEngine.StreamKey(trusted, 100, "speechrecognition")
            val capture = captures(engine).getValue(key)
            assertTrue(entries(engine, "pendingMicrophone").containsKey(key))
            assertFalse(unverified.pairVerify.isVerified)

            // Exercises the real close path, including media.onSessionClosed, for an extra TCP peer.
            unverified.close()

            assertNotNull("Live stream feedback must survive another connection's cleanup", engine.onFeedback(trusted))
            assertTrue(entries(engine, "audioMeta").containsKey(key))
            assertTrue(entries(engine, "pendingMicrophone").containsKey(key))
            assertSame(capture, captures(engine)[key])
            assertTrue("The owner's scheduled microphone start must still happen",
                microphoneStarted.await(3, TimeUnit.SECONDS))
            val before = capture.file.length()
            repeat(16) { capture.record(byteArrayOf(1, 2), null, null, null) }
            assertTrue("The owner's capture must remain writable", capture.file.length() > before)

            trusted.close()

            assertNull(engine.onFeedback(trusted))
            assertTrue(entries(engine, "audioMeta").isEmpty())
            assertTrue(entries(engine, "pendingMicrophone").isEmpty())
            assertTrue(captures(engine).isEmpty())
            val finalLength = capture.file.length()
            repeat(16) { capture.record(byteArrayOf(3, 4), null, null, null) }
            assertEquals("Owner cleanup must close its capture", finalLength, capture.file.length())
        } finally {
            unverified.close()
            trusted.close()
        }
    }

    private fun session(engine: CarPlayMediaEngine, verified: Boolean): AirPlaySession {
        val pairings = PairingStore()
        val socket = object : Socket() {
            override fun getRemoteSocketAddress(): SocketAddress = InetSocketAddress(InetAddress.getLoopbackAddress(), 1234)
        }
        return AirPlaySession(socket,
            AirPlayConfig("test", "02:00:00:00:00:02", "02:00:00:00:00:01", "1.0",
                main = AirPlayDisplayConfig(800, 480)),
            AirPlayIdentity.generate(), pairings, null,
            object : AirPlaySessionListener { override val wantsTrace = false }, engine,
        ).also { if (verified) AirPlaySessionTestPairing.verify(it, pairings) }
    }

    private fun entries(engine: CarPlayMediaEngine, name: String): Map<*, *> =
        CarPlayMediaEngine::class.java.getDeclaredField(name).apply { isAccessible = true }.get(engine) as Map<*, *>

    @Suppress("UNCHECKED_CAST")
    private fun captures(engine: CarPlayMediaEngine): Map<CarPlayMediaEngine.StreamKey, AudioPacketCapture> =
        entries(engine, "audioCaptures") as Map<CarPlayMediaEngine.StreamKey, AudioPacketCapture>
}
