package net.wolvy.player.internal

import android.content.Context
import android.util.Log
import com.google.android.gms.tasks.Tasks
import com.google.android.play.core.integrity.IntegrityManagerFactory
import com.google.android.play.core.integrity.IntegrityServiceException
import com.google.android.play.core.integrity.IntegrityTokenRequest
import com.google.android.play.core.integrity.model.IntegrityErrorCode
import net.wolvy.player.WolvyError
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit

/**
 * App protection: proves this app to Wolvy with the customer's own Play Integrity, for this
 * install's device key ([DeviceSigner]), and keeps the app key id Wolvy gives back. A proven app
 * signs app_render_video, the licence requests and the offline report with its device key, and
 * Wolvy treats it like Wolvy Player.
 *
 * 1. `POST {api}/app_challenge` says how the app proves itself. `method: null` means the account
 *    has not set up protection for this app: the app plays unproven (browser rules).
 * 2. A Classic Play Integrity token, with no Cloud project number (so it runs under the project
 *    linked to the app in the customer's Play Console) and the nonce of [AppSigning.bound], which
 *    covers the device key.
 * 3. `POST {api}/app_attest` with the device key checks it and answers an app key id (6 hours).
 *    The answer holds no secret: the device key signs.
 *
 * Every failure falls back to unproven, and is not tried again for a while, so playback never
 * waits on it twice. A phone without a device key plays unproven. A refusal from Wolvy (rooted
 * phone, a copy of the app) is kept ([lastRefusal]) so the error shown when the account requires
 * proven apps says why. Keys, waits and refusals live in a [KeyCache]: the SDK's own sources share
 * one per process, so players and downloads make one proof per account between them. Only called
 * on background threads.
 */
internal class AppAttestor(
    private val appId: String,
    private val sdk: String,
    private val apiBase: String,
    private val tokens: IntegrityTokens,
    private val deviceSigner: () -> DeviceSigner?,
    private val post: (String, Map<String, String>, Map<String, String>) -> WolvyHttp.Answer = WolvyHttp::postForm,
    private val clock: () -> Long = { System.currentTimeMillis() / 1000 },
    private val sleep: (Long) -> Unit = { Thread.sleep(it) },
    private val keys: KeyCache = KeyCache(),
) {
    /**
     * A proven app's key: its public id, its end ([expiresAt], on Wolvy's clock) and the device key
     * that signs with it. [clockOffset] is Wolvy's clock minus the phone's, in seconds, learned when
     * the key was issued: the timestamps sent and the key's renewal follow Wolvy's clock, so a phone
     * whose clock is wrong by minutes or hours still signs requests Wolvy accepts.
     */
    class AppKey(
        val accountId: Long,
        val keyId: String,
        val expiresAt: Long,
        private val signer: DeviceSigner,
        val clockOffset: Long = 0,
    ) {
        /** This install's device id (header X-Wolvy-Device). */
        val deviceId: String = DeviceKeys.deviceId(signer.publicPoint)

        /** Wolvy's time when the phone's clock reads [deviceNow] (Unix seconds). */
        fun serverTime(deviceNow: Long): Long = deviceNow + clockOffset

        /**
         * The four signature headers of one request. [body] is the exact body sent, [device] the
         * X-Wolvy-Device header sent with it (or empty), [tokenHash] the licence token's SHA-256
         * (hex, or empty). [deviceNow] is the phone's clock; the timestamp sent is Wolvy's
         * ([serverTime]). [nonce] must be new for every request.
         */
        fun headers(purpose: String, body: ByteArray, device: String, tokenHash: String, deviceNow: Long, nonce: String): Map<String, String> {
            val ts = serverTime(deviceNow).toString()
            val message = AppSigning.requestMessage(purpose, keyId, ts, nonce, device, AppSigning.sha256Hex(body), tokenHash)
            return linkedMapOf(
                "X-Wolvy-App-Key-Id" to keyId,
                "X-Wolvy-App-Timestamp" to ts,
                "X-Wolvy-App-Nonce" to nonce,
                "X-Wolvy-App-Signature" to AppSigning.b64url(signer.sign(message.toByteArray(Charsets.UTF_8))),
            )
        }
    }

    /**
     * App keys, waits and refusals per API base, app and account. [PROCESS] is shared by the SDK's
     * own sources, so every player and the downloads of one process use one proof (one Play
     * Integrity request) and its key; the key id is public and bound to this install's device key,
     * so sharing it gives nothing away. One proof at a time per key: other callers wait for it.
     */
    class KeyCache {
        class Entry {
            var key: AppKey? = null
            var waitUntil: Long = 0
            @Volatile var lastRefusal: WolvyError? = null
        }

        private val entries = HashMap<String, Entry>()

        @Synchronized
        fun entry(apiBase: String, appId: String, accountId: Long): Entry =
            entries.getOrPut("${apiBase.trimEnd('/')}\n$appId\n$accountId") { Entry() }

        companion object {
            /** The one this process's players and downloads share. */
            val PROCESS: KeyCache = KeyCache()
        }
    }

    /** Gets a Play Integrity token. Throws [IntegrityFailure] when it cannot. */
    fun interface IntegrityTokens {
        fun classicToken(nonce: String): String
    }

    /** [interrupted]: the thread was interrupted (a player released meanwhile), so there is no outcome. */
    class IntegrityFailure(val code: Int, val retryable: Boolean, message: String?, val interrupted: Boolean = false) : Exception(message)

    companion object {
        private const val TAG = "WolvyPlayer"
        /** Renew the key this long before it ends. */
        private const val RENEW_MARGIN = 60L
        /** How long to play unproven before trying again, by cause. */
        private const val AGAIN_NOT_SET_UP = 600L
        private const val AGAIN_REFUSED = 600L
        private const val AGAIN_FAILED = 300L
        private const val AGAIN_NETWORK = 30L
        /** Play Integrity: attempts for a transient error, and the first wait (doubled each time). */
        private const val ATTEMPTS = 3
        private const val FIRST_WAIT_MS = 1_000L

        /** The only app key id accepted: `4.{expires_at}.{device_key}.{32 hex}`. */
        private val KEY_ID = Regex("^4\\.([0-9]{10})\\.([A-Za-z0-9_-]{87})\\.([0-9a-f]{32})$")

        /** Whether [keyId] is an app key id for the device key [deviceKey], ending at [expiresAt]. */
        fun validKeyId(keyId: String, deviceKey: String, expiresAt: Long): Boolean {
            val m = KEY_ID.matchEntire(keyId) ?: return false
            return m.groupValues[2] == deviceKey && m.groupValues[1].toLongOrNull() == expiresAt
        }
    }

    /** Wolvy's last refusal of this app's proof for [accountId] (device_compromised, app_not_genuine, …), if any. */
    fun lastRefusal(accountId: Long): WolvyError? = keys.entry(apiBase, appId, accountId).lastRefusal

    /** This install's device id, or null when the phone has no device key. */
    val deviceId: String? get() = deviceSigner()?.let { DeviceKeys.deviceId(it.publicPoint) }

    /**
     * A valid app key for [accountId], or null to play unproven. While a proof for the same key is
     * running, other callers wait for it and share its outcome.
     */
    fun keyFor(accountId: Long): AppKey? {
        val e = keys.entry(apiBase, appId, accountId)
        synchronized(e) {
            val now = clock()
            e.key?.let { if (it.expiresAt - it.serverTime(now) > RENEW_MARGIN) return it }
            if (now < e.waitUntil) return null
            return try {
                attest(accountId, e).also { e.key = it; e.lastRefusal = null }
            } catch (u: Unproven) {
                e.key = null
                // An interrupted proof (the player that asked was released) says nothing about
                // the app: no wait, so the next caller proves it at once.
                if (u.interrupted || Thread.currentThread().isInterrupted) {
                    Log.i(TAG, "app protection: proof interrupted (${u.reason})")
                    return null
                }
                Log.i(TAG, "app protection: playing unproven (${u.reason})")
                e.waitUntil = now + u.againAfter
                null
            }
        }
    }

    /**
     * Wolvy refused [key] (it ended, or the phone's clock moved since it was issued): the next
     * request proves the app again. A key another caller has proven meanwhile is kept.
     */
    fun invalidate(key: AppKey) {
        val e = keys.entry(apiBase, appId, key.accountId)
        synchronized(e) {
            if (e.key === key) {
                e.key = null
                e.waitUntil = 0
            }
        }
    }

    private class Unproven(val reason: String, val againAfter: Long, val interrupted: Boolean = false) : Exception(reason)

    private fun headers() = mapOf("X-Wolvy-Platform" to "android", "X-Wolvy-App-Id" to appId, "X-Wolvy-SDK" to sdk)

    private fun call(endpoint: String, form: Map<String, String>): WolvyHttp.Answer =
        try {
            post("${apiBase.trimEnd('/')}/$endpoint", headers(), form)
        } catch (e: WolvyError) {
            throw Unproven("$endpoint: ${e.reason}", AGAIN_NETWORK)
        }

    private fun attest(accountId: Long, entry: KeyCache.Entry): AppKey {
        val signer = try { deviceSigner() } catch (e: Exception) { null }
            ?: throw Unproven("no device key", AGAIN_FAILED)
        val point = signer.publicPoint
        val deviceKey = DeviceKeys.deviceKey(point)

        val account = accountId.toString()
        val ch = call("app_challenge", mapOf("user_id" to account))
        if (ch.json.optString("status") != "success") {
            throw Unproven("app_challenge: ${ch.json.optString("code").ifEmpty { "http_${ch.status}" }}",
                if (ch.status == 429 || ch.status >= 500) AGAIN_NETWORK else AGAIN_NOT_SET_UP)
        }
        val method = if (ch.json.isNull("method")) "" else ch.json.optString("method")
        if (method != "play_integrity") throw Unproven("not set up for this app", AGAIN_NOT_SET_UP)
        val challenge = ch.json.optString("challenge")
        if (!Regex("^[0-9a-f]{64}$").matches(challenge)) throw Unproven("bad challenge", AGAIN_FAILED)

        val nonce = AppSigning.playIntegrityNonce(AppSigning.bound(challenge, accountId, "android", appId, point))
        val token = integrityToken(nonce)

        val at = call("app_attest", mapOf("user_id" to account, "challenge" to challenge, "token" to token, "device_key" to deviceKey))
        val j = at.json
        if (j.optString("status") == "success") {
            val keyId = j.optString("key_id")
            val expires = j.optLong("expires_at", 0)
            val ttl = j.optLong("ttl", 0)
            // Only a key id for this device key, and no secret in the answer: anything else plays
            // unproven.
            if (j.has("key") || ttl <= 0 || !validKeyId(keyId, deviceKey, expires)) {
                throw Unproven("unexpected app key answer", AGAIN_FAILED)
            }
            // Wolvy issued the key at expires_at - ttl on its own clock: how far the phone's is off.
            val offset = (expires - ttl) - clock()
            return AppKey(accountId, keyId, expires, signer, offset)
        }
        val code = j.optString("code").ifEmpty { "http_${at.status}" }
        if (code == "device_compromised" || code == "app_not_genuine" || code == "attestation_failed") {
            entry.lastRefusal = WolvyError(
                if (code == "device_compromised") WolvyError.Code.DEVICE_NOT_SUPPORTED else WolvyError.Code.PLAYBACK_ERROR,
                j.optString("message").ifEmpty { "This app couldn't verify itself." }, code,
            )
        }
        // Busy or failing for a moment (429, 5xx), as for the challenge: try again soon.
        val brief = code == "attestation_failed" || at.status == 429 || at.status >= 500
        throw Unproven("app_attest: $code", if (brief) AGAIN_NETWORK else AGAIN_REFUSED)
    }

    /** Google asks for retries on transient errors: up to [ATTEMPTS], waiting 1 s, then 2 s. */
    private fun integrityToken(nonce: String): String {
        var wait = FIRST_WAIT_MS
        for (attempt in 1..ATTEMPTS) {
            try {
                return tokens.classicToken(nonce)
            } catch (e: IntegrityFailure) {
                if (e.interrupted) throw Unproven("Play Integrity interrupted", 0, interrupted = true)
                if (!e.retryable || attempt == ATTEMPTS) {
                    throw Unproven("Play Integrity ${e.code}", if (e.retryable) AGAIN_NETWORK else AGAIN_FAILED)
                }
                try {
                    sleep(wait)
                } catch (i: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw Unproven("Play Integrity interrupted", 0, interrupted = true)
                }
                wait *= 2
            }
        }
        throw Unproven("Play Integrity", AGAIN_FAILED)
    }
}

/** Classic Play Integrity tokens from Google Play services, with no Cloud project number. */
internal class PlayIntegrityTokens(context: Context) : AppAttestor.IntegrityTokens {
    private val app = context.applicationContext

    private companion object {
        val RETRYABLE = setOf(
            IntegrityErrorCode.NETWORK_ERROR,
            IntegrityErrorCode.TOO_MANY_REQUESTS,
            IntegrityErrorCode.GOOGLE_SERVER_UNAVAILABLE,
            IntegrityErrorCode.CLIENT_TRANSIENT_ERROR,
            IntegrityErrorCode.INTERNAL_ERROR,
        )
    }

    override fun classicToken(nonce: String): String {
        val task = try {
            IntegrityManagerFactory.create(app).requestIntegrityToken(IntegrityTokenRequest.builder().setNonce(nonce).build())
        } catch (e: Exception) {
            // No Play Integrity on this device at all (no Google Play services).
            throw AppAttestor.IntegrityFailure(0, false, e.javaClass.simpleName)
        }
        return try {
            Tasks.await(task, 30, TimeUnit.SECONDS).token()
        } catch (e: ExecutionException) {
            val cause = e.cause
            if (cause is IntegrityServiceException) {
                throw AppAttestor.IntegrityFailure(cause.errorCode, cause.errorCode in RETRYABLE, cause.message)
            }
            throw AppAttestor.IntegrityFailure(0, false, cause?.javaClass?.simpleName)
        } catch (e: java.util.concurrent.TimeoutException) {
            throw AppAttestor.IntegrityFailure(0, true, "timeout")
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw AppAttestor.IntegrityFailure(0, false, "interrupted", interrupted = true)
        }
    }
}
