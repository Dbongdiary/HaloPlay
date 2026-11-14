package com.shilapi.xcertplay.update

import com.sun.net.httpserver.HttpServer
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MalformedURLException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** HaloPlay: upstream downloader tests adapted for the intentionally disabled update transport. */
class UpdateClientTest {
    @get:Rule val temporaryFolder = TemporaryFolder()
    private lateinit var server: HttpServer
    private lateinit var executor: ExecutorService
    private lateinit var root: String
    private val requests = AtomicInteger()

    @Before fun startServer() {
        server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        root = "http://${server.address.hostString}:${server.address.port}"
        executor = Executors.newSingleThreadExecutor()
        server.executor = executor
        server.createContext("/") { exchange ->
            requests.incrementAndGet()
            val bytes = "unexpected update request".toByteArray()
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
    }

    @After fun stopServer() {
        server.stop(0)
        executor.shutdownNow()
    }

    @Test fun metadataFetchRefusesBeforeCallingTheConnectionFactory() {
        val opens = AtomicInteger()
        assertThrows(IOException::class.java) {
            UpdateClient.fetchText("$root/releases", "application/json", "HaloPlay/test") {
                opens.incrementAndGet()
                it.openConnection()
            }
        }
        assertEquals(0, opens.get())
        assertEquals(0, requests.get())
    }

    @Test fun defaultMetadataFetchDoesNotSendAnHttpRequest() {
        assertThrows(IOException::class.java) {
            UpdateClient.fetchText("$root/releases", null, "HaloPlay/test")
        }
        assertEquals(0, requests.get())
    }

    @Test fun disabledDownloadNeitherConnectsNorCreatesFilesNorReportsProgress() {
        val destination = File(temporaryFolder.root, "update/HaloPlay.apk")
        val reports = AtomicInteger()
        assertThrows(IOException::class.java) {
            UpdateClient.download("$root/apk", destination) { _, _ -> reports.incrementAndGet() }
        }
        assertEquals(0, requests.get())
        assertEquals(0, reports.get())
        assertFalse(destination.exists())
        assertFalse(destination.parentFile!!.exists())
    }

    @Test fun refusedDownloadDoesNotOverwriteOrDeleteAnExistingLocalFile() {
        val destination = temporaryFolder.newFile("existing.apk").apply { writeText("keep local file") }
        assertThrows(IOException::class.java) {
            UpdateClient.download("$root/apk", destination) { _, _ -> fail("disabled download reported progress") }
        }
        assertEquals("keep local file", destination.readText())
        assertEquals(0, requests.get())
    }

    @Test fun disabledOperationsFailBeforeParsingTheirUrl() {
        val metadata = assertThrows(IOException::class.java) {
            UpdateClient.fetchText("not a URL", null, "HaloPlay/test")
        }
        val download = assertThrows(IOException::class.java) {
            UpdateClient.download("not a URL", File(temporaryFolder.root, "unused.apk")) { _, _ -> }
        }
        assertFalse(metadata is MalformedURLException)
        assertFalse(download is MalformedURLException)
    }
}
