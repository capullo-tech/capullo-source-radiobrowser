package tech.capullo.source.radiobrowser.shazam

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.io.OutputStream
import java.io.Reader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * The song detection asks a station's address whether it is an HLS playlist. What answers there
 * is often the live stream, which has no end, and the round that asks can be cancelled while it
 * waits. Each test that would never return with the defect has a time limit in its place.
 */
class CaptureCallsTest {

    /** What one connection gets after the status line; [awaitClientGone] is for a body that waits. */
    private class Exchange(val path: String, val out: OutputStream, private val input: Reader) {
        fun awaitClientGone() {
            try {
                while (input.read() >= 0) Unit
            } catch (_: IOException) {
            }
        }
    }

    /**
     * Answers a GET of a path in [redirects] with 302 to its value, and every other GET with 200
     * and no length, then [body] writes until it returns or fails.
     */
    private class Server(
        private val redirects: Map<String, String>,
        private val body: (Exchange) -> Unit,
    ) {
        private val socket = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
        val paths = CopyOnWriteArrayList<String>()

        /** One permit per request that has arrived. */
        val arrived = Semaphore(0)

        /** One permit per connection that is over: its body returned, or the client closed it. */
        val over = Semaphore(0)

        init {
            thread(isDaemon = true) {
                while (true) {
                    val client = try {
                        socket.accept()
                    } catch (_: IOException) {
                        return@thread
                    }
                    thread(isDaemon = true) { serve(client) }
                }
            }
        }

        private fun serve(client: Socket) = client.use {
            val input = client.getInputStream().bufferedReader(Charsets.ISO_8859_1)
            val path = input.readLine()?.split(' ')?.getOrNull(1) ?: return
            while (!input.readLine().isNullOrEmpty()) Unit
            paths += path
            arrived.release()
            try {
                val out = client.getOutputStream()
                val target = redirects[path]
                if (target != null) {
                    val head = "HTTP/1.1 302 Found\r\nLocation: $target\r\n" +
                        "Content-Length: 0\r\nConnection: close\r\n\r\n"
                    out.write(head.toByteArray())
                    return
                }
                out.write("HTTP/1.1 200 OK\r\nConnection: close\r\n\r\n".toByteArray())
                out.flush()
                body(Exchange(path, out, input))
            } catch (_: IOException) {
            } finally {
                over.release()
            }
        }

        fun url(path: String) = "http://127.0.0.1:${socket.localPort}$path"

        fun close() = socket.close()
    }

    // The app's own read timeout: a test that passes only because a read timed out would take 40 s
    // and run into its limit.
    private val client = OkHttpClient.Builder().readTimeout(40, TimeUnit.SECONDS).build()
    private val calls = CaptureCalls(client)
    private var server: Server? = null

    private fun serve(
        redirects: Map<String, String> = emptyMap(),
        body: (Exchange) -> Unit,
    ): Server = Server(redirects, body).also { server = it }

    private fun text(vararg lines: String): (Exchange) -> Unit = { it.out.write(lines.joinToString("\n").toByteArray()) }

    @After
    fun stop() {
        server?.close()
    }

    @Test(timeout = 10_000)
    fun `a live stream is refused after its first bytes and its connection is closed`() {
        val audio = ByteArray(4096) { 0x55 }
        val server = serve { while (true) it.out.write(audio) }

        assertNull(calls.playlist(server.url("/live.mp3")))
        assertTrue(server.over.tryAcquire(5, TimeUnit.SECONDS))
    }

    @Test(timeout = 20_000)
    fun `a body that starts as a playlist and has no end is given up`() {
        val lines = "#EXTINF:10.0,\nsegment.ts\n".repeat(200).toByteArray()
        val server = serve {
            it.out.write("#EXTM3U\n".toByteArray())
            while (true) it.out.write(lines)
        }

        assertNull(calls.playlist(server.url("/endless.m3u8")))
        assertTrue(server.over.tryAcquire(5, TimeUnit.SECONDS))
    }

    @Test(timeout = 10_000)
    fun `a media playlist gives its segments, oldest first, without the ad segments`() {
        val server = serve(
            body = text(
                "#EXTM3U",
                "#EXT-X-VERSION:3",
                "#EXT-X-TARGETDURATION:10",
                "#EXTINF:10.0,",
                "a.ts",
                "#EXTINF:10.0,VAST",
                "ad.ts",
                "#EXT-X-DISCONTINUITY",
                "#EXTINF:10.0,",
                "http://cdn.example/b.ts",
            ),
        )

        assertEquals(
            listOf(server.url("/live/a.ts"), "http://cdn.example/b.ts"),
            calls.hlsSegments(server.url("/live/list.m3u8")),
        )
    }

    @Test(timeout = 10_000)
    fun `a master playlist leads to the segments of its first variant`() {
        val master = text(
            "#EXTM3U",
            "#EXT-X-STREAM-INF:BANDWIDTH=64000",
            "low/list.m3u8",
            "#EXT-X-STREAM-INF:BANDWIDTH=128000",
            "high/list.m3u8",
        )
        val media = text("#EXTM3U", "#EXT-X-TARGETDURATION:10", "#EXTINF:10.0,", "s1.ts")
        val server = serve { if (it.path == "/master.m3u8") master(it) else media(it) }

        assertEquals(listOf(server.url("/low/s1.ts")), calls.hlsSegments(server.url("/master.m3u8")))
        assertEquals(listOf("/master.m3u8", "/low/list.m3u8"), server.paths)
    }

    @Test(timeout = 10_000)
    fun `a segment named with a path from the root is asked for at the root`() {
        val server = serve(
            body = text(
                "#EXTM3U",
                "#EXT-X-TARGETDURATION:4",
                "#EXTINF:4.0,",
                "/accs3/fip/s1.ts",
                "#EXTINF:4.0,",
                "s2.ts",
            ),
        )

        assertEquals(
            listOf(server.url("/accs3/fip/s1.ts"), server.url("/fip/s2.ts")),
            calls.hlsSegments(server.url("/fip/list.m3u8")),
        )
    }

    @Test(timeout = 10_000)
    fun `after a redirect the lines are relative to the address that answered`() {
        val master = text("#EXTM3U", "#EXT-X-STREAM-INF:BANDWIDTH=64000", "low/list.m3u8")
        val media = text("#EXTM3U", "#EXT-X-TARGETDURATION:10", "#EXTINF:10.0,", "s1.ts")
        val server = serve(
            redirects = mapOf(
                "/api/station/" to "/cdn/ch2/master.m3u8",
                "/cdn/ch2/low/list.m3u8" to "/edge/list.m3u8",
            ),
        ) { if (it.path == "/cdn/ch2/master.m3u8") master(it) else media(it) }

        assertEquals(
            listOf(server.url("/edge/s1.ts")),
            calls.hlsSegments(server.url("/api/station/")),
        )
        assertEquals(
            listOf(
                "/api/station/",
                "/cdn/ch2/master.m3u8",
                "/cdn/ch2/low/list.m3u8",
                "/edge/list.m3u8",
            ),
            server.paths,
        )
    }

    @Test(timeout = 10_000)
    fun `a plain m3u names the station's stream, which is not a segment`() {
        val server = serve(
            body = text("#EXTM3U", "#EXTINF:-1,Station", "http://127.0.0.1:9/live.mp3"),
        )

        assertNull(calls.hlsSegments(server.url("/station.m3u")))
    }

    @Test(timeout = 20_000)
    fun `cancelling a round closes the call it waits in`() = runBlocking {
        val server = serve { it.awaitClientGone() }
        val request = Request.Builder().url(server.url("/quiet.mp3")).build()

        val round = launch(Dispatchers.IO) {
            captureRound(client) { calls ->
                // As a step of a round does: an error of its call is not the round's.
                runCatching { calls.execute(request).use { it.body?.source()?.request(1) } }
                ensureActive()
            }
        }
        assertTrue(server.arrived.tryAcquire(5, TimeUnit.SECONDS))
        round.cancel()

        withTimeout(5_000) { round.join() }
        assertTrue(server.over.tryAcquire(5, TimeUnit.SECONDS))
    }

    @Test(timeout = 10_000)
    fun `a cancelled round opens no further call`() {
        val server = serve(body = text("#EXTM3U"))
        calls.cancel()

        assertThrows(IOException::class.java) {
            calls.execute(Request.Builder().url(server.url("/next")).build())
        }
        assertEquals(emptyList<String>(), server.paths)
    }
}
