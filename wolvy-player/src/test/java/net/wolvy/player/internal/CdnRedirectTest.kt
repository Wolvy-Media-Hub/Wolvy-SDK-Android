package net.wolvy.player.internal

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.NoRouteToHostException
import java.net.ServerSocket
import java.net.URL
import java.util.Collections
import kotlin.concurrent.thread

/** Media requests: the CDN headers reach the CDN only, on every redirect hop (local HTTP servers). */
class CdnRedirectTest {
    /** An HTTP server on 127.0.0.1: [answer] gives the raw response for a path; every request is recorded. */
    private class Server(private val answer: (path: String) -> String) : AutoCloseable {
        private val socket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val port = socket.localPort
        /** Path and headers (names in lower case) of each request. */
        val seen: MutableList<Pair<String, Map<String, String>>> = Collections.synchronizedList(mutableListOf())

        init {
            thread(isDaemon = true) {
                while (!socket.isClosed) {
                    val s = try { socket.accept() } catch (e: Exception) { break }
                    try {
                        s.use { c ->
                            val input = BufferedInputStream(c.getInputStream())
                            fun line(): String {
                                val b = StringBuilder()
                                while (true) {
                                    val ch = input.read()
                                    if (ch < 0 || ch == '\n'.code) break
                                    if (ch != '\r'.code) b.append(ch.toChar())
                                }
                                return b.toString()
                            }
                            val path = line().split(' ').getOrElse(1) { "" }
                            val headers = HashMap<String, String>()
                            var length = 0
                            while (true) {
                                val h = line()
                                if (h.isEmpty()) break
                                val name = h.substringBefore(':').trim().lowercase()
                                headers[name] = h.substringAfter(':').trim()
                                if (name == "content-length") length = headers.getValue(name).toInt()
                            }
                            repeat(length) { input.read() }
                            seen += path to headers
                            c.getOutputStream().apply { write(answer(path).toByteArray()); flush() }
                        }
                    } catch (e: IOException) {
                    }
                }
            }
        }

        override fun close() = socket.close()
    }

    private fun ok(body: String = "ok") = "HTTP/1.1 200 OK\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n$body"
    private fun redirect(code: Int, to: String) = "HTTP/1.1 $code Moved\r\nLocation: $to\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"

    private val servers = mutableListOf<Server>()
    private fun server(answer: (String) -> String) = Server(answer).also { servers += it }

    @After fun stop() = servers.forEach { it.close() }

    private val cdnHeaders = mapOf("X-CDN-Token" to "cdn-token", "X-CDN-Exp" to "1795300000", "X-CDN-Session" to "s1")
    private val base = mapOf("User-Agent" to "wolvy-android/test", "Range" to "bytes=0-99")

    private fun connect(url: String, cdnPort: Int, method: String = "GET", body: ByteArray? = null, headers: Map<String, String> = base) =
        CdnHttpDataSource.connect(URL(url), method, body, headers, { cdnHeaders }, { it.port == cdnPort })

    private fun Map<String, String>.cdnNames() = keys.filter { it.startsWith("x-cdn-") }

    @Test fun aRedirectOffTheCdnGetsNoCdnHeaders() {
        val other = server { ok("segment") }
        val cdn = server { redirect(302, "http://127.0.0.1:${other.port}/elsewhere/seg.m4s") }
        val c = connect("http://127.0.0.1:${cdn.port}/1/v/dash/seg.m4s", cdn.port)
        assertEquals(200, c.responseCode)
        assertEquals("segment", c.inputStream.readBytes().toString(Charsets.UTF_8))
        c.disconnect()
        val (_, atCdn) = cdn.seen.single()
        assertEquals("cdn-token", atCdn["x-cdn-token"])
        assertEquals("s1", atCdn["x-cdn-session"])
        val (path, offCdn) = other.seen.single()
        assertEquals("/elsewhere/seg.m4s", path)
        assertTrue(offCdn.cdnNames().isEmpty())
        // The request's own headers still go along.
        assertEquals("wolvy-android/test", offCdn["user-agent"])
        assertEquals("bytes=0-99", offCdn["range"])
    }

    @Test fun aRedirectWithinTheCdnKeepsThem() {
        val cdn = server { path -> if (path == "/a") redirect(301, "/b") else ok() }
        val c = connect("http://127.0.0.1:${cdn.port}/a", cdn.port)
        assertEquals(200, c.responseCode)
        c.disconnect()
        assertEquals(listOf("/a", "/b"), cdn.seen.map { it.first })
        cdn.seen.forEach { (_, h) -> assertEquals("cdn-token", h["x-cdn-token"]) }
    }

    @Test fun cdnHeadersAlreadyInTheRequestNeverLeaveTheCdn() {
        val other = server { ok() }
        val cdn = server { redirect(307, "http://127.0.0.1:${other.port}/x") }
        connect("http://127.0.0.1:${cdn.port}/m.mpd", cdn.port, headers = base + ("X-CDN-Token" to "stale")).disconnect()
        assertEquals("cdn-token", cdn.seen.single().second["x-cdn-token"])
        assertTrue(other.seen.single().second.cdnNames().isEmpty())
        // A request that starts off the CDN never gets them at all.
        val plain = server { ok() }
        connect("http://127.0.0.1:${plain.port}/x", cdn.port, headers = base + ("x-cdn-session" to "s1")).disconnect()
        assertTrue(plain.seen.single().second.cdnNames().isEmpty())
    }

    @Test fun redirectLoopsEnd() {
        val loop = server { redirect(302, "/again") }
        assertThrows(NoRouteToHostException::class.java) { connect("http://127.0.0.1:${loop.port}/start", loop.port) }
        assertEquals(21, loop.seen.size)
    }

    @Test fun noRedirectToAnotherProtocolNorOfAPostAfter307() {
        val cdn = server { path -> if (path == "/p") redirect(307, "/q") else redirect(302, "https://127.0.0.1:1/x") }
        val toHttps = connect("http://127.0.0.1:${cdn.port}/m", cdn.port)
        assertEquals(302, toHttps.responseCode)
        toHttps.disconnect()
        val post = connect("http://127.0.0.1:${cdn.port}/p", cdn.port, method = "POST", body = byteArrayOf(1, 2))
        assertEquals(307, post.responseCode)
        post.disconnect()
        assertEquals(listOf("/m", "/p"), cdn.seen.map { it.first })
    }

    @Test fun onlyHttpsUnderTheCdnDomainIsTheCdn() {
        assertTrue(CdnHttpDataSource.onCdn(URL("https://25001.wolvy-cdn.net/1/v/dash/manifest.mpd")))
        assertFalse(CdnHttpDataSource.onCdn(URL("http://25001.wolvy-cdn.net/x")))
        assertFalse(CdnHttpDataSource.onCdn(URL("https://wolvy-cdn.net.example.com/x")))
        assertFalse(CdnHttpDataSource.onCdn(URL("https://evilwolvy-cdn.net/x")))
        assertTrue(CdnHttpDataSource.isCdnHeader("x-cdn-token"))
        assertFalse(CdnHttpDataSource.isCdnHeader("X-Wolvy-App-Id"))
    }
}
