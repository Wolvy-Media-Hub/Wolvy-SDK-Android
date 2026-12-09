package net.wolvy.player.internal

import net.wolvy.player.AppRenderVideoSource
import net.wolvy.player.WolvyError
import net.wolvy.player.WolvyVideo
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** App protection: the strings (against values Wolvy's server computed) and the attestor's flow. */
class AppProtectionTest {

    // ---- The same strings as Wolvy's server ----

    @Test fun nonceMatchesTheServer() {
        // php: wolvy_pi_nonce('wolvy-attest|1|00e1|29|android|net.wolvy.test')
        assertEquals("blLwGXgU2RelOSVhB8AWCuLW2lEbewRyYmo22RgrTPY", AppSigning.playIntegrityNonce("wolvy-attest|1|00e1|29|android|net.wolvy.test"))
    }

    @Test fun base64UrlMatchesTheJdk() {
        val jdk = java.util.Base64.getUrlEncoder().withoutPadding()
        for (n in 0..40) {
            val bytes = ByteArray(n) { (it * 37 + n * 11).toByte() }
            assertEquals("length $n", jdk.encodeToString(bytes), AppSigning.b64url(bytes))
        }
        assertEquals("_-8", AppSigning.b64url(byteArrayOf(0xff.toByte(), 0xef.toByte())))
    }

    // ---- The attestor ----------------------------------------------------------------------

    private class Fake {
        var signer: DeviceSigner? = DeviceKeyTest.signer()
        val calls = mutableListOf<Pair<String, Map<String, String>>>()
        val answers = ArrayDeque<WolvyHttp.Answer>()
        var now = 1_795_288_000L
        val slept = mutableListOf<Long>()
        val nonces = mutableListOf<String>()
        val tokenResults = ArrayDeque<() -> String>()

        fun answer(status: Int, json: String) = answers.addLast(WolvyHttp.Answer(status, JSONObject(json)))

        fun attestor(keys: AppAttestor.KeyCache = AppAttestor.KeyCache(), apiBase: String = "https://wolvy.net/api", sdk: String = "wolvy-android/0.2.0") = AppAttestor(
            appId = "net.wolvy.test", sdk = sdk, apiBase = apiBase,
            tokens = { nonce -> nonces += nonce; (tokenResults.removeFirstOrNull() ?: { "tok" })() },
            deviceSigner = { signer },
            post = { url, headers, form ->
                assertEquals("android", headers["X-Wolvy-Platform"])
                assertEquals("net.wolvy.test", headers["X-Wolvy-App-Id"])
                calls += url.substringAfterLast('/') to form
                answers.removeFirstOrNull() ?: throw WolvyError(WolvyError.Code.NETWORK_ERROR, "down", "network")
            },
            clock = { now },
            sleep = { slept += it },
            keys = keys,
        )

        fun challenge() = answer(200, """{"status":"success","method":"play_integrity","challenge":"${"a".repeat(64)}"}""")
    }

    private val challenge = "a".repeat(64)
    private val deviceKey = DeviceKeyTest.DEVICE_KEY
    private fun keyId(exp: Long = 1795309600, device: String = deviceKey) = "4.$exp.$device.${"0123456789abcdef".repeat(2)}"
    private fun v4(exp: Long = 1795309600, extra: String = "") =
        """{"status":"success","key_id":"${keyId(exp)}","expires_at":$exp,"ttl":21600,"device_level":"device"$extra}"""

    @Test fun provesTheAppForItsDeviceKeyAndKeepsTheKeyId() {
        val f = Fake()
        f.answer(200, """{"status":"success","method":"play_integrity","challenge":"$challenge","expires_in":120}""")
        f.answer(200, v4())
        val a = f.attestor()
        val k = a.keyFor(29)
        assertNotNull(k)
        assertEquals(keyId(), k!!.keyId)
        assertEquals(1795309600L, k.expiresAt)
        assertEquals(DeviceKeyTest.DEVICE_ID, k.deviceId)
        assertEquals(listOf("app_challenge", "app_attest"), f.calls.map { it.first })
        assertEquals(mapOf("user_id" to "29", "challenge" to challenge, "token" to "tok", "device_key" to deviceKey), f.calls[1].second)
        // The nonce proves the bound string for this challenge, account, app and device key.
        assertEquals(
            AppSigning.playIntegrityNonce("wolvy-attest|2|$challenge|29|android|net.wolvy.test|014b468e67755a73519182ef8754aeb7219c66d09542235d92c216d0ad95d264"),
            f.nonces.single(),
        )
        // Kept until a minute before it ends.
        f.now += 21000
        assertSame(k, a.keyFor(29))
        assertEquals(2, f.calls.size)
        f.now += 560
        f.answer(200, """{"status":"success","method":null}""")
        assertNull(a.keyFor(29))
    }

    @Test fun notSetUpPlaysUnprovenAndWaits() {
        val f = Fake()
        f.answer(200, """{"status":"success","method":null}""")
        val a = f.attestor()
        assertNull(a.keyFor(29))
        assertNull(a.keyFor(29))
        assertEquals(1, f.calls.size) // not asked again for ten minutes
        f.now += 601
        f.answer(200, """{"status":"success","method":null}""")
        assertNull(a.keyFor(29))
        assertEquals(2, f.calls.size)
    }

    @Test fun refusalIsKeptForTheError() {
        val f = Fake()
        f.answer(200, """{"status":"success","method":"play_integrity","challenge":"$challenge"}""")
        f.answer(403, """{"status":"error","code":"device_compromised","message":"This device doesn't pass security checks."}""")
        val a = f.attestor()
        assertNull(a.keyFor(29))
        assertEquals("device_compromised", a.lastRefusal(29)?.reason)
        assertEquals(WolvyError.Code.DEVICE_NOT_SUPPORTED, a.lastRefusal(29)?.code)
        assertNull(a.lastRefusal(30))
    }

    @Test fun anythingButAV4KeyIdForThisDeviceIsUnproven() {
        val answers = listOf(
            // A key id of another form, with a secret.
            """{"status":"success","key_id":"3.1795309600.${"b".repeat(32)}","key":"k1","expires_at":1795309600,"ttl":21600}""",
            // A v4 key id, but a secret along with it.
            v4(extra = ""","key":"k1""""),
            // A key id for another device key.
            """{"status":"success","key_id":"${keyId(device = "A".repeat(87))}","expires_at":1795309600,"ttl":21600}""",
            // A key id whose end is not the answer's.
            """{"status":"success","key_id":"${keyId(1795309601)}","expires_at":1795309600,"ttl":21600}""",
            // No ttl.
            """{"status":"success","key_id":"${keyId()}","expires_at":1795309600}""",
            // A key id that would add a header line.
            """{"status":"success","key_id":"${keyId()}\r\nX-Injected: 1","expires_at":1795309600,"ttl":21600}""",
        )
        for (answer in answers) {
            val f = Fake()
            f.answer(200, """{"status":"success","method":"play_integrity","challenge":"$challenge"}""")
            f.answer(200, answer)
            assertNull(answer, f.attestor().keyFor(29))
        }
    }

    @Test fun noDeviceKeyPlaysUnprovenWithoutAsking() {
        val f = Fake()
        f.signer = null
        assertNull(f.attestor().keyFor(29))
        assertTrue(f.calls.isEmpty())
        assertTrue(f.nonces.isEmpty())
    }

    @Test fun transientPlayIntegrityErrorsAreRetried() {
        val f = Fake()
        f.answer(200, """{"status":"success","method":"play_integrity","challenge":"$challenge"}""")
        f.answer(200, v4())
        f.tokenResults.addLast { throw AppAttestor.IntegrityFailure(-3, true, "network") }
        f.tokenResults.addLast { throw AppAttestor.IntegrityFailure(-8, true, "too many") }
        f.tokenResults.addLast { "tok3" }
        assertNotNull(f.attestor().keyFor(29))
        assertEquals(listOf(1000L, 2000L), f.slept)
    }

    @Test fun noPlayServicesPlaysUnproven() {
        val f = Fake()
        f.answer(200, """{"status":"success","method":"play_integrity","challenge":"$challenge"}""")
        f.tokenResults.addLast { throw AppAttestor.IntegrityFailure(-6, false, "no play services") }
        val a = f.attestor()
        assertNull(a.keyFor(29))
        assertEquals(listOf("app_challenge"), f.calls.map { it.first }) // never sent to app_attest
        assertTrue(f.slept.isEmpty())
    }

    @Test fun networkTroublePlaysUnprovenBriefly() {
        val f = Fake() // no answers: every call fails
        val a = f.attestor()
        assertNull(a.keyFor(29))
        f.now += 31
        assertNull(a.keyFor(29))
        assertEquals(2, f.calls.size)
    }

    @Test fun aBusyOrFailingAppAttestWaitsBriefly() {
        // 429 and 5xx from app_attest are a moment's trouble, as for the challenge: 30 s, not 10 minutes.
        for (status in listOf(429, 500, 503)) {
            val f = Fake()
            f.challenge()
            f.answer(status, """{"status":"error","code":"${if (status == 429) "rate_limited" else "not_available"}"}""")
            val a = f.attestor()
            assertNull(a.keyFor(29))
            f.now += 29
            assertNull(a.keyFor(29))
            assertEquals("still waiting at $status", 2, f.calls.size)
            f.now += 2
            f.challenge()
            f.answer(200, v4(exp = f.now + 21600))
            assertNotNull("proved again after 30 s at $status", a.keyFor(29))
        }
        // A refusal that is not about load still waits ten minutes.
        val f = Fake()
        f.challenge()
        f.answer(403, """{"status":"error","code":"app_not_genuine"}""")
        val a = f.attestor()
        assertNull(a.keyFor(29))
        f.now += 31
        assertNull(a.keyFor(29))
        assertEquals(2, f.calls.size)
    }

    @Test fun anInterruptedProofLeavesNoWait() {
        // A player released while Play Integrity runs interrupts its thread: no outcome, so the
        // next caller (another player, the downloads) proves the app at once.
        val f = Fake()
        val keys = AppAttestor.KeyCache()
        f.challenge()
        f.tokenResults.addLast { throw AppAttestor.IntegrityFailure(0, false, "interrupted", interrupted = true) }
        assertNull(f.attestor(keys).keyFor(29))
        f.challenge()
        f.answer(200, v4())
        assertNotNull(f.attestor(keys).keyFor(29))
        assertEquals(listOf("app_challenge", "app_challenge", "app_attest"), f.calls.map { it.first })
    }

    @Test fun aProofOnAnInterruptedThreadLeavesNoWait() {
        // Interrupted while waiting between Play Integrity attempts, or during a request.
        val f = Fake()
        val keys = AppAttestor.KeyCache()
        f.challenge()
        f.tokenResults.addLast { throw AppAttestor.IntegrityFailure(-3, true, "network") }
        val sleeping = AppAttestor(
            appId = "net.wolvy.test", sdk = "x", apiBase = "https://wolvy.net/api",
            tokens = { (f.tokenResults.removeFirstOrNull() ?: { "tok" })() },
            deviceSigner = { f.signer },
            post = { url, _, _ -> f.calls += url.substringAfterLast('/') to emptyMap(); f.answers.removeFirst() },
            clock = { f.now },
            sleep = { throw InterruptedException() },
            keys = keys,
        )
        var result: AppAttestor.AppKey? = null
        var interrupted = false
        Thread {
            result = sleeping.keyFor(29)
            interrupted = Thread.currentThread().isInterrupted
        }.apply { start(); join(5000) }
        assertNull(result)
        assertTrue(interrupted)                     // the interrupt is kept for the caller
        f.challenge()
        f.answer(200, v4())
        assertNotNull(f.attestor(keys).keyFor(29))  // no wait was written
    }

    @Test fun anotherAccountGetsItsOwnKey() {
        val f = Fake()
        f.answer(200, """{"status":"success","method":"play_integrity","challenge":"$challenge"}""")
        f.answer(200, v4())
        val a = f.attestor()
        assertNotNull(a.keyFor(29))
        f.answer(200, """{"status":"success","method":null}""")
        assertNull(a.keyFor(30))
        assertEquals("30", f.calls.last().second["user_id"])
    }

    // ---- the phone's clock ------------------------------------------------------------------

    @Test fun aPhoneClockHoursAheadSignsWithWolvysTimeAndKeepsItsKey() {
        val f = Fake()
        f.now = 1_795_288_000L + 7 * 3600            // Wolvy issues at 1795288000 (expires_at - ttl)
        f.challenge()
        f.answer(200, v4())
        val a = f.attestor()
        val k = a.keyFor(29)!!
        assertEquals(-7 * 3600L, k.clockOffset)
        assertEquals(1_795_288_000L, k.serverTime(f.now))
        val h = k.headers(AppSigning.PURPOSE_RENDER, byteArrayOf(1), "", "", f.now, "0".repeat(32))
        assertEquals("1795288000", h["X-Wolvy-App-Timestamp"])
        // Not proved again at every request: the key's end is on Wolvy's clock.
        assertSame(k, a.keyFor(29))
        f.now += 21000
        assertSame(k, a.keyFor(29))
        assertEquals(2, f.calls.size)
        f.now += 560                                  // a minute before Wolvy's end: renewed
        f.answer(200, """{"status":"success","method":null}""")
        assertNull(a.keyFor(29))
        assertEquals(3, f.calls.size)
    }

    @Test fun aPhoneClockMinutesBehindSignsWithWolvysTime() {
        val f = Fake()
        f.now = 1_795_288_000L - 600
        f.challenge()
        f.answer(200, v4())
        val k = f.attestor().keyFor(29)!!
        assertEquals(600L, k.clockOffset)
        val h = k.headers(AppSigning.PURPOSE_LICENCE, byteArrayOf(1), "", "ab", f.now + 30, "0".repeat(32))
        assertEquals("1795288030", h["X-Wolvy-App-Timestamp"])
    }

    // ---- one proof per account, shared ------------------------------------------------------

    @Test fun attestorsSharingACacheProveOncePerAccountAndApi() {
        val f = Fake()
        val keys = AppAttestor.KeyCache()
        f.challenge()
        f.answer(200, v4())
        val k = f.attestor(keys).keyFor(29)
        assertNotNull(k)
        // Another player (or the downloads, or a wrapper with its own SDK name): the same key, no new proof.
        assertSame(k, f.attestor(keys, sdk = "wolvy-flutter/1.0.0+android.1.0.0").keyFor(29))
        assertEquals(2, f.calls.size)
        assertEquals(1, f.nonces.size)
        // Another account, or another API base, proves on its own.
        f.answer(200, """{"status":"success","method":null}""")
        assertNull(f.attestor(keys).keyFor(30))
        f.answer(200, """{"status":"success","method":null}""")
        assertNull(f.attestor(keys, apiBase = "https://staging.example/api").keyFor(29))
        assertEquals(4, f.calls.size)
        // A refusal is kept per account too.
        assertNull(f.attestor(keys).lastRefusal(29))
    }

    @Test fun callersWaitForTheProofInFlight() {
        val f = Fake()
        val keys = AppAttestor.KeyCache()
        f.challenge()
        f.answer(200, v4())
        val inPlayIntegrity = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        f.tokenResults.addLast { inPlayIntegrity.countDown(); release.await(); "tok" }
        val results = java.util.Collections.synchronizedList(mutableListOf<AppAttestor.AppKey?>())
        val first = Thread { results += f.attestor(keys).keyFor(29) }.apply { start() }
        assertTrue(inPlayIntegrity.await(5, java.util.concurrent.TimeUnit.SECONDS))
        val second = Thread { results += f.attestor(keys).keyFor(29) }.apply { start() }
        Thread.sleep(200)
        assertTrue(second.isAlive)                     // waiting for the first proof, not making its own
        release.countDown()
        first.join(5000)
        second.join(5000)
        assertEquals(2, results.size)
        assertNotNull(results[0])
        assertSame(results[0], results[1])
        assertEquals(1, f.nonces.size)                 // one Play Integrity request
        assertEquals(listOf("app_challenge", "app_attest"), f.calls.map { it.first })
    }

    @Test fun invalidatingKeepsAKeyProvenMeanwhile() {
        val f = Fake()
        val keys = AppAttestor.KeyCache()
        f.challenge()
        f.answer(200, v4())
        val a = f.attestor(keys)
        val k1 = a.keyFor(29)!!
        a.invalidate(k1)
        f.challenge()
        f.answer(200, v4())
        val k2 = a.keyFor(29)!!
        assertNotSame(k1, k2)
        // A second caller refused with the old key: the new one stays.
        f.attestor(keys).invalidate(k1)
        assertSame(k2, a.keyFor(29))
        assertEquals(4, f.calls.size)
    }

    @Test fun unprovenSourceSendsNoKey() {
        // The String constructor has no attestor: no app-key headers, as in 0.1.
        val video = WolvyVideo("vid1", 29, "vt")
        val e = assertThrows(WolvyError::class.java) {
            AppRenderVideoSource("com.example.app", "x/1.0.0", "http://127.0.0.1:9/api").fetch(video, null)
        }
        assertEquals("network", e.reason)
        assertFalse(e.message.isNullOrEmpty())
    }
}
