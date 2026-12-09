package net.wolvy.player

import net.wolvy.player.internal.AppAttestor
import net.wolvy.player.internal.AppSigning
import net.wolvy.player.internal.DeviceKeyTest
import net.wolvy.player.internal.SoftwareDeviceSigner
import net.wolvy.player.internal.WolvyHttp
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.BufferedInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URLDecoder
import kotlin.concurrent.thread

/** The client of app_render_video against a local HTTP server (a plain socket: no extra test library). */
class AppRenderVideoSourceTest {
    private lateinit var server: ServerSocket
    private var port = 0
    @Volatile private var status = 200
    @Volatile private var body = """{"status":"success","token":"t","server_id":"25001","session_id":"s1"}"""
    private val seenHeaders = HashMap<String, String>()
    private var seenForm = mapOf<String, String>()
    private var seenBody = ByteArray(0)
    private var seenPath = ""
    private var seenMethod = ""
    /** Every request: its headers and exact body. */
    private val requests = java.util.Collections.synchronizedList(mutableListOf<Pair<Map<String, String>, ByteArray>>())

    @Before fun start() {
        server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        port = server.localPort
        thread(isDaemon = true) {
            while (!server.isClosed) {
                val socket = try { server.accept() } catch (e: Exception) { break }
                // A client that stops reading (an answer too large for it) ends only that exchange.
                try { socket.use { s ->
                    val input = BufferedInputStream(s.getInputStream())
                    fun line(): String {
                        val b = StringBuilder()
                        while (true) {
                            val c = input.read()
                            if (c < 0 || c == '\n'.code) break
                            if (c != '\r'.code) b.append(c.toChar())
                        }
                        return b.toString()
                    }
                    val request = line().split(' ')
                    seenMethod = request[0]
                    seenPath = request.getOrElse(1) { "" }
                    var length = 0
                    seenHeaders.clear()
                    while (true) {
                        val h = line()
                        if (h.isEmpty()) break
                        val name = h.substringBefore(':').trim()
                        val value = h.substringAfter(':').trim()
                        seenHeaders[name] = value
                        if (name.equals("Content-Length", ignoreCase = true)) length = value.toInt()
                    }
                    val form = ByteArray(length)
                    var read = 0
                    while (read < length) { val n = input.read(form, read, length - read); if (n < 0) break; read += n }
                    seenBody = form
                    requests += HashMap(seenHeaders) to form
                    seenForm = form.toString(Charsets.UTF_8).split('&').filter { it.isNotEmpty() }
                        .associate { kv -> kv.substringBefore('=') to URLDecoder.decode(kv.substringAfter('='), "UTF-8") }
                    val bytes = body.toByteArray()
                    val out = s.getOutputStream()
                    out.write("HTTP/1.1 $status X\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray())
                    out.write(bytes)
                    out.flush()
                } } catch (e: java.io.IOException) {
                }
            }
        }
    }

    @After fun stop() = server.close()

    private fun source() = AppRenderVideoSource("com.example.app", "wolvy-android/9.9.9", "http://127.0.0.1:$port/api")
    private val video = WolvyVideo("vid_1", 42, "v.t+/=")

    @Test fun sendsWhatTheEndpointExpects() {
        val d = source().fetch(video, sessionId = null)
        assertEquals("POST", seenMethod)
        assertEquals("/api/app_render_video", seenPath)   // the extensionless address
        assertEquals("android", seenHeaders["X-Wolvy-Platform"])
        assertEquals("com.example.app", seenHeaders["X-Wolvy-App-Id"])
        assertEquals("wolvy-android/9.9.9", seenHeaders["X-Wolvy-SDK"])
        assertEquals("application/x-www-form-urlencoded", seenHeaders["Content-Type"])
        assertEquals(mapOf("user_id" to "42", "video_id" to "vid_1", "vt" to "v.t+/="), seenForm)
        assertEquals("s1", d.sessionId)
        assertEquals("http://127.0.0.1:$port/api/process_videos/widevine?token=t", d.licenceUrl)
    }

    @Test fun sendsTheSessionBackWhenAskingAgain() {
        source().fetch(video, sessionId = "0123456789abcdef0123456789abcdef")
        assertEquals("0123456789abcdef0123456789abcdef", seenForm["session_id"])
    }

    @Test fun refusalsBecomeErrorsWithTheServersCode() {
        status = 403
        body = """{"status":"error","code":"app_not_allowed","message":"This app is not allowed."}"""
        val e = assertThrows(WolvyError::class.java) { source().fetch(video, null) }
        assertEquals(WolvyError.Code.PLAYBACK_ERROR, e.code)
        assertEquals("app_not_allowed", e.reason)
    }

    @Test fun anErrorEnvelopeWithHttp200IsStillAnError() {
        body = """{"status":"error","code":"viewer_token_required","message":"Sign a viewer token."}"""
        assertEquals("viewer_token_required", assertThrows(WolvyError::class.java) { source().fetch(video, null) }.reason)
    }

    @Test fun aServerErrorPageIsANetworkError() {
        status = 502
        body = "<html>Bad gateway</html>"
        val e = assertThrows(WolvyError::class.java) { source().fetch(video, null) }
        assertEquals(WolvyError.Code.NETWORK_ERROR, e.code)
        assertEquals("http_502", e.reason)
    }

    private val device = DeviceKeyTest.signer()
    private val keyId = "4.1795309600.${DeviceKeyTest.DEVICE_KEY}.${"d".repeat(32)}"

    /** Calls the faked attestor made (app_challenge, app_attest). */
    private val attestCalls = java.util.Collections.synchronizedList(mutableListOf<String>())

    /**
     * A source whose attestor proves the app at once (its two calls are faked; the rest goes to the
     * local server). Wolvy issues the key at 1795288000; [deviceNow] is the phone's clock.
     */
    private fun provenSource(signer: SoftwareDeviceSigner = device, deviceNow: () -> Long = { 1_795_288_000L }): AppRenderVideoSource {
        val challenge = "c".repeat(64)
        val point = signer.publicPoint
        val id = "4.1795309600.${AppSigning.b64url(point)}.${"d".repeat(32)}"
        val attestor = AppAttestor(
            "com.example.app", "wolvy-android/9.9.9", "http://unused/api",
            tokens = { "tok" },
            deviceSigner = { signer },
            post = { url, _, _ ->
                attestCalls += url.substringAfterLast('/')
                WolvyHttp.Answer(200, JSONObject(
                    if (url.endsWith("app_challenge")) """{"status":"success","method":"play_integrity","challenge":"$challenge"}"""
                    else """{"status":"success","key_id":"$id","expires_at":1795309600,"ttl":21600}""",
                ))
            },
            clock = deviceNow,
        )
        return AppRenderVideoSource("com.example.app", "wolvy-android/9.9.9", "http://127.0.0.1:$port/api", attestor, deviceNow)
    }

    /** The message the server rebuilds from a request's headers and exact body, and whether the signature verifies. */
    private fun verifies(headers: Map<String, String>, body: ByteArray, purpose: String, tokenHash: String = "", point: ByteArray = DeviceKeyTest.point): Boolean {
        val message = AppSigning.requestMessage(
            purpose, headers.getValue("X-Wolvy-App-Key-Id"), headers.getValue("X-Wolvy-App-Timestamp"),
            headers.getValue("X-Wolvy-App-Nonce"), headers["X-Wolvy-Device"] ?: "", AppSigning.sha256Hex(body), tokenHash,
        )
        return SoftwareDeviceSigner.verify(point, message.toByteArray(), SoftwareDeviceSigner.b64urlDecode(headers.getValue("X-Wolvy-App-Signature")))
    }

    @Test fun aProvenAppSignsTheExactRenderBody() {
        body = """{"status":"success","token":"lic.tok.en","server_id":"25001","session_id":"s1","attested":true}"""
        val d = provenSource().fetch(video, null)
        assertEquals(keyId, seenHeaders["X-Wolvy-App-Key-Id"])
        assertEquals("1795288000", seenHeaders["X-Wolvy-App-Timestamp"])
        assertTrue(Regex("^[0-9a-f]{32}$").matches(seenHeaders.getValue("X-Wolvy-App-Nonce")))
        assertNull(seenHeaders["X-Wolvy-Device"])             // playing names no device
        assertTrue(verifies(seenHeaders, seenBody, "render"))
        assertFalse(verifies(seenHeaders, seenBody + '&'.code.toByte(), "render"))
        assertEquals(true, d.attested)
        // No old-style licence headers: each licence request is signed when it is made.
        assertTrue(d.licenceHeaders.isEmpty())
    }

    @Test fun aPhoneWhoseClockIsOffSignsWithWolvysTime() {
        // Wolvy accepts timestamps within five minutes of its own clock.
        for (skew in listOf(7 * 3600L, -3600L, 400L)) {
            requests.clear()
            attestCalls.clear()
            var now = 1_795_288_000L + skew
            body = """{"status":"success","token":"lic.tok.en","server_id":"25001","session_id":"s1","attested":true}"""
            val source = provenSource { now }
            val d = source.fetch(video, null)
            assertEquals("1795288000", requests[0].first["X-Wolvy-App-Timestamp"])
            now += 120
            source.fetch(video, null)
            assertEquals("1795288120", requests[1].first["X-Wolvy-App-Timestamp"])
            // Licence requests too.
            assertEquals("1795288120", d.licenceRequestHeaders(byteArrayOf(8, 1))["X-Wolvy-App-Timestamp"])
            // Proved once, not at every request.
            assertEquals(listOf("app_challenge", "app_attest"), attestCalls.toList())
            requests.forEach { (h, b) -> assertTrue(verifies(h, b, "render")) }
        }
    }

    @Test fun aHugeAnswerFailsTheRequestNotTheApp() {
        // A valid answer, were it read whole: refused for its size alone.
        body = """{"status":"success","token":"t","server_id":"25001","pad":"${"x".repeat(2 shl 20)}"}"""
        val e = assertThrows(WolvyError::class.java) { source().fetch(video, null) }
        assertEquals("bad_answer", e.reason)
        status = 502
        assertEquals("http_502", assertThrows(WolvyError::class.java) { source().fetch(video, null) }.reason)
    }

    @Test fun aDeeplyNestedAnswerFailsTheRequestNotTheApp() {
        val depth = 200_000
        body = """{"status":"success","x":${"[".repeat(depth)}${"]".repeat(depth)}}"""
        assertEquals("bad_answer", assertThrows(WolvyError::class.java) { source().fetch(video, null) }.reason)
        // Brackets inside strings do not count; ordinary nesting reads.
        body = """{"status":"success","token":"t","server_id":"25001","title":"${"[{".repeat(500)}","chapters":[{"start":1,"end":2,"title":"a"}]}"""
        assertEquals(1, source().fetch(video, null).chapters.size)
    }

    @Test fun everyRenderRequestHasANewNonce() {
        val source = provenSource()
        source.fetch(video, null)
        source.fetch(video, null)
        assertEquals(2, requests.size)
        assertNotEquals(requests[0].first["X-Wolvy-App-Nonce"], requests[1].first["X-Wolvy-App-Nonce"])
        requests.forEach { (h, b) -> assertTrue(verifies(h, b, "render")) }
    }

    @Test fun aDownloadNamesAndSignsTheDevice() {
        body = """{"status":"success","token":"lic.tok.en","server_id":"25001","attested":true,
            "offline":{"download_id":12,"seconds":604800,"expires_at":1796000000,"tier":"HD","report_key":"rk"}}"""
        provenSource().fetchOffline(video, AppRenderVideoSource.OfflineAsk("download", 720, null))
        assertEquals(DeviceKeyTest.DEVICE_ID, seenHeaders["X-Wolvy-Device"])
        assertEquals("download", seenForm["purpose"])
        assertEquals("720", seenForm["height"])
        assertTrue(verifies(seenHeaders, seenBody, "render"))
        // The device line is part of what is signed.
        assertFalse(verifies(seenHeaders - "X-Wolvy-Device", seenBody, "render"))
    }

    @Test fun licenceRequestsAreSignedEachTimeOverTheirBody() {
        body = """{"status":"success","token":"lic.tok.en","server_id":"25001","attested":true}"""
        val d = provenSource().fetch(video, null)
        val challenge1 = byteArrayOf(8, 1, 2, 3)
        val challenge2 = byteArrayOf(8, 1, 2, 4)
        val h1 = d.licenceRequestHeaders(challenge1)
        val h2 = d.licenceRequestHeaders(challenge2)
        val tokenHash = AppSigning.sha256Hex("lic.tok.en".toByteArray())
        assertEquals(keyId, h1["X-Wolvy-App-Key-Id"])  // the key the licence token was issued to
        assertNull(h1["X-Wolvy-Device"])
        assertTrue(verifies(h1, challenge1, "licence", tokenHash))
        assertTrue(verifies(h2, challenge2, "licence", tokenHash))
        assertFalse(verifies(h1, challenge2, "licence", tokenHash))
        assertFalse(verifies(h1, challenge1, "render", tokenHash))
        assertNotEquals(h1["X-Wolvy-App-Nonce"], h2["X-Wolvy-App-Nonce"])
        assertFalse(h1.keys.any { it.startsWith("X-Wolvy-Licence-") })
    }

    @Test fun anUnprovenAnswerGetsNoLicenceSignature() {
        body = """{"status":"success","token":"t","server_id":"25001","attested":false}"""
        val d = provenSource().fetch(video, null)
        assertEquals(false, d.attested)
        assertEquals(emptyMap<String, String>(), d.licenceRequestHeaders(byteArrayOf(1)))
    }

    @Test fun theOfflineReportIsSignedOverItsExactJson() {
        body = """{"status":"success","downloads":[]}"""
        val json = """{"user_id":42,"downloads":[{"download_id":12,"deleted":false,"plays":[],"sig":"ab"}]}"""
        val answer = provenSource().sync(42, json)
        assertEquals("success", answer.json.optString("status"))
        assertEquals("/api/app_offline_sync", seenPath)
        assertEquals("application/json", seenHeaders["Content-Type"])
        assertEquals(json, seenBody.toString(Charsets.UTF_8))
        assertEquals(DeviceKeyTest.DEVICE_ID, seenHeaders["X-Wolvy-Device"])
        assertTrue(verifies(seenHeaders, seenBody, "sync"))
    }

    @Test fun anUnprovenSourceCannotDownloadOrReport() {
        val plain = AppRenderVideoSource("com.example.app", "x/1.0.0", "http://127.0.0.1:$port/api")
        assertEquals("attestation_required", assertThrows(WolvyError::class.java) {
            plain.fetchOffline(video, AppRenderVideoSource.OfflineAsk("download", 720, null))
        }.reason)
        assertEquals("attestation_required", assertThrows(WolvyError::class.java) { plain.sync(42, "{}") }.reason)
        assertTrue(requests.isEmpty())
    }

    @Test fun aRefusedAppKeyIsProvedAgainOnce() {
        status = 403
        body = """{"status":"error","code":"app_key_invalid","message":"Prove the app again."}"""
        assertEquals("app_key_invalid", assertThrows(WolvyError::class.java) { provenSource().fetch(video, null) }.reason)
        assertEquals(2, requests.size)
    }

    @Test fun noServerIsANetworkError() {
        server.close()
        val e = assertThrows(WolvyError::class.java) {
            AppRenderVideoSource("com.example.app", "x/1.0.0", "http://127.0.0.1:$port/api").fetch(video, null)
        }
        assertEquals(WolvyError.Code.NETWORK_ERROR, e.code)
        assertEquals("network", e.reason)
    }
}
