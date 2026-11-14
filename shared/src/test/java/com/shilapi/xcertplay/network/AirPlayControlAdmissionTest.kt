package com.shilapi.xcertplay.network

import com.shilapi.xcertplay.airplay.*
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE)
class AirPlayControlAdmissionTest {
    private fun config() = AirPlayConfig("test", "test", "", "1", AirPlayDisplayConfig(800, 480), port = 0)

    @Test fun overCapacityConnectionsAreClosedAndReleasedSlotsCanBeReused() {
        val controller = Robolectric.buildService(CarPlayVpnService::class.java).create()
        val service = controller.get()
        val accepted = LinkedBlockingQueue<AirPlayTcpAccepted>()
        val clients = mutableListOf<Socket>()
        val address = InetAddress.getByName("127.0.0.1")
        try {
            assertEquals(CarPlayVpnService.AttachResult.Started,
                service.attachWireless(address, config(), AirPlayIdentity.generate(), PairingStore(), null,
                    object : AirPlaySessionListener {
                        override fun onTcpAccepted(event: AirPlayTcpAccepted) { accepted.add(event) }
                    }, object : AirPlayMediaHandler {}, listenerIdentity = AirPlayListenerIdentity(1)))
            repeat(CarPlayVpnService.MAX_CONTROL_SESSIONS) {
                clients += Socket(address, service.boundPort()!!)
                assertNotNull(accepted.poll(2, TimeUnit.SECONDS))
            }
            awaitCount(service, 16)
            assertHandshakeReadDeadlines(service)
            Socket(address, service.boundPort()!!).use { refused ->
                refused.soTimeout = 2_000
                val closed = try { refused.getInputStream().read() == -1 }
                catch (_: SocketException) { true }
                assertTrue("A seventeenth connection must not create another control session", closed)
            }
            assertNull(accepted.poll())
            clients.removeAt(0).close()
            awaitCount(service, 15)
            clients += Socket(address, service.boundPort()!!)
            assertNotNull(accepted.poll(2, TimeUnit.SECONDS))
            awaitCount(service, 16)
        } finally {
            clients.forEach { runCatching { it.close() } }
            service.detach()
            assertEquals(0, sessionCount(service))
            controller.destroy()
        }
    }

    @Test fun anUnverifiedIdleSocketClosesAndRunsSessionCleanup() {
        val cleaned = CountDownLatch(1)
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { listener ->
            Socket(InetAddress.getLoopbackAddress(), listener.localPort).use { client ->
                val accepted = listener.accept().apply { soTimeout = 100 }
                val session = AirPlaySession(accepted, config(), AirPlayIdentity.generate(), PairingStore(), null,
                    object : AirPlaySessionListener {}, object : AirPlayMediaHandler {
                        override fun onSessionClosed(session: AirPlaySession) { cleaned.countDown() }
                    })
                try {
                    session.start()
                    assertTrue("Idle expiry must close the session through its normal cleanup path", cleaned.await(3, TimeUnit.SECONDS))
                    assertTrue(session.isClosed)
                    assertTrue(accepted.isClosed)
                    client.soTimeout = 1_000
                    assertEquals(-1, client.getInputStream().read())
                } finally { session.close() }
            }
        }
    }

    @Test fun aSocketClosedBeforeItsWorkerStartsStillReleasesSessionResources() {
        val cleaned = CountDownLatch(1)
        val ended = CountDownLatch(1)
        val closedSocket = Socket().apply { close() }
        val session = AirPlaySession(closedSocket, config(), AirPlayIdentity.generate(), PairingStore(), null,
            object : AirPlaySessionListener {
                override fun onSessionEnded(session: AirPlaySession) { ended.countDown() }
            }, object : AirPlayMediaHandler {
                override fun onSessionClosed(session: AirPlaySession) { cleaned.countDown() }
            })
        try {
            session.start()
            assertTrue("Failure during socket setup must run media cleanup", cleaned.await(3, TimeUnit.SECONDS))
            assertTrue("The admission owner must receive session-ended cleanup", ended.await(3, TimeUnit.SECONDS))
            assertTrue(session.isClosed)
        } finally { session.close() }
    }

    private fun sessionCount(service: CarPlayVpnService): Int {
        val type = CarPlayVpnService::class.java
        val lock = type.getDeclaredField("sessionsLock").apply { isAccessible = true }.get(service)
        return synchronized(lock) {
            (type.getDeclaredField("sessions").apply { isAccessible = true }.get(service) as Set<*>).size
        }
    }

    private fun awaitCount(service: CarPlayVpnService, expected: Int) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (sessionCount(service) != expected && System.nanoTime() < deadline) Thread.sleep(5)
        assertEquals("Admission and disconnect cleanup must maintain the session count", expected, sessionCount(service))
    }

    private fun assertHandshakeReadDeadlines(service: CarPlayVpnService) {
        val type = CarPlayVpnService::class.java
        val lock = type.getDeclaredField("sessionsLock").apply { isAccessible = true }.get(service)
        synchronized(lock) {
            val sessions = type.getDeclaredField("sessions").apply { isAccessible = true }.get(service) as Set<*>
            val socketField = AirPlaySession::class.java.getDeclaredField("socket").apply { isAccessible = true }
            sessions.forEach { session -> assertEquals(60_000, (socketField.get(session) as Socket).soTimeout) }
        }
    }
}
