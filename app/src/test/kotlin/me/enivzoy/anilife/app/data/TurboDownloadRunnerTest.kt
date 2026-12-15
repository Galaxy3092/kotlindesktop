package me.enivzoy.anilife.app.data

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.Executors
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class TurboDownloadRunnerTest {
    @Test
    fun connectionBudgetScalesWithBatchSize() {
        assertEquals(8, TurboDownloadEngine.connectionsFor(1))
        assertEquals(8, TurboDownloadEngine.connectionsFor(12))
        assertEquals(12, TurboDownloadEngine.connectionsFor(24))
        assertEquals(12, TurboDownloadEngine.connectionsFor(64))
    }

    @Test
    fun downloadsDirectFileAndPreservesHeaders() = runBlocking {
        val payload = ByteArray(512 * 1024) { (it % 251).toByte() }
        val seen = mutableListOf<String>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = Executors.newCachedThreadPool()
        server.createContext("/episode.mp4") { exchange ->
            synchronized(seen) {
                seen += exchange.requestHeaders.getFirst("Referer").orEmpty()
                seen += exchange.requestHeaders.getFirst("Cookie").orEmpty()
                seen += exchange.requestHeaders.getFirst("Authorization").orEmpty()
            }
            val range = exchange.requestHeaders.getFirst("Range")
            if (range != null) {
                val match = Regex("bytes=(\\d+)-(\\d*)").find(range)
                val start = match?.groupValues?.get(1)?.toIntOrNull()?.coerceIn(0, payload.lastIndex) ?: 0
                val end = match?.groupValues?.get(2)?.toIntOrNull()?.coerceIn(start, payload.lastIndex) ?: payload.lastIndex
                val length = end - start + 1
                exchange.responseHeaders.add("Accept-Ranges", "bytes")
                exchange.responseHeaders.add("Content-Range", "bytes $start-$end/${payload.size}")
                exchange.sendResponseHeaders(206, length.toLong())
                exchange.responseBody.use { it.write(payload, start, length) }
            } else {
                exchange.responseHeaders.add("Accept-Ranges", "bytes")
                exchange.sendResponseHeaders(200, payload.size.toLong())
                exchange.responseBody.use { it.write(payload) }
            }
        }
        server.start()
        try {
            val root = Files.createTempDirectory("anilife-turbo")
            val url = "http://127.0.0.1:${server.address.port}/episode.mp4"
            val job = DownloadJob(title = "Runner Test", episode = 1.0, url = url, audio = "sub", downloadRoot = root)
            var lastFraction: Float? = null
            val result = TurboDownloadRunner().run(
                job,
                url,
                mapOf(
                    "Referer" to "https://example.test/",
                    "Cookie" to "session=abc",
                    "Authorization" to "Bearer token",
                ),
            ) { _, total, fraction ->
                if (total != null && total > 0L) lastFraction = fraction
            }
            assertEquals(payload.size.toLong(), result.bytes)
            assertTrue(Files.isRegularFile(result.path))
            assertTrue(payload.contentEquals(Files.readAllBytes(result.path)))
            assertTrue(seen.contains("https://example.test/"))
            assertTrue(seen.contains("session=abc"))
            assertTrue(seen.contains("Bearer token"))
            assertNotNull(lastFraction)
            assertTrue(lastFraction!! in 0f..1f)
        } finally {
            server.stop(0)
        }
    }
}
