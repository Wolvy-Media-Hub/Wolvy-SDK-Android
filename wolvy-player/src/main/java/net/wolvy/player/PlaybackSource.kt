package net.wolvy.player

import android.content.Context
import android.util.Log
import net.wolvy.player.internal.AppAttestor
import net.wolvy.player.internal.AppSigning
import net.wolvy.player.internal.KeystoreDeviceSigner
import net.wolvy.player.internal.LicenceSigner
import net.wolvy.player.internal.PlayIntegrityTokens
import net.wolvy.player.internal.WolvyHttp

/**
 * Where playback data comes from. The default, [AppRenderVideoSource], asks
 * `https://wolvy.net/api/app_render_video`; another source can supply it differently (Wolvy
 * Player keeps its own attested endpoint).
 */
public fun interface PlaybackSource {
    /**
     * Returns playback data for [video]. Called on a background thread.
     *
     * @param sessionId set when the player asks again during the same viewing (a fresh licence
     *   token after an error, or after 5 minutes); send it back so the viewing stays one session.
     * @throws WolvyError when the video cannot be played.
     */
    @Throws(WolvyError::class)
    public fun fetch(video: WolvyVideo, sessionId: String?): PlaybackData
}

/**
 * The SDK's own source: `POST {apiBase}/app_render_video` with the app's package name.
 * The package name must be on the account's Allowed apps (Settings → Apps).
 *
 * Built from a [Context] (the default in [WolvyPlayer]), it also proves the app is genuine when
 * the account has set up app protection for it (the dashboard's Protection panel: the
 * customer's own Play Integrity). A proven app signs its requests with a key kept in the phone's
 * Android Keystore and is treated like Wolvy Player: with App-Only on, it plays on phones with
 * software DRM too. Without the setup, or when the proof fails, it plays unproven, under the same
 * rules as a browser, unless the account only allows proven apps. Every source built from a
 * [Context] in one process shares the proof: one per account, not one per player.
 *
 * @param appId the Android package name, sent as X-Wolvy-App-Id.
 * @param sdk the SDK's name and version, sent as X-Wolvy-SDK (wrappers send their own).
 */
public class AppRenderVideoSource internal constructor(
    private val appId: String,
    private val sdk: String,
    private val apiBase: String,
    private val attestor: AppAttestor?,
    private val clock: () -> Long = { System.currentTimeMillis() / 1000 },
    private val nonces: () -> String = AppSigning::newNonce,
) : PlaybackSource {

    /** Without app protection: the app is never proven. */
    @JvmOverloads
    public constructor(
        appId: String,
        sdk: String = DEFAULT_SDK,
        apiBase: String = PlaybackData.DEFAULT_API_BASE,
    ) : this(appId, sdk, apiBase, null)

    /** Uses the app's own package name, and proves the app when its protection is set up. */
    @JvmOverloads
    public constructor(
        context: Context,
        sdk: String = DEFAULT_SDK,
        apiBase: String = PlaybackData.DEFAULT_API_BASE,
    ) : this(
        context.packageName, sdk, apiBase,
        AppAttestor(
            context.packageName, sdk, apiBase, PlayIntegrityTokens(context), KeystoreDeviceSigner::get,
            keys = AppAttestor.KeyCache.PROCESS,
        ),
    )

    private companion object {
        val DEFAULT_SDK = "wolvy-android/${BuildConfig.SDK_VERSION}"
        val KEY_REFUSED = setOf("app_key_expired", "app_key_invalid")
    }

    override fun fetch(video: WolvyVideo, sessionId: String?): PlaybackData =
        withKeyRetry(video.accountId) { key -> once(video, sessionId, null, key) }

    /**
     * What a download or a renewal sends besides the playback fields (offline downloads):
     * [purpose] `download` or `renew`, the rendition's [height] (a new Android download) and the
     * server's [downloadId] (a renewal, or a download that continues). The device is this
     * install's device key.
     */
    internal class OfflineAsk(val purpose: String, val height: Int?, val downloadId: Long?)

    /** A download or a renewal. Only a proven app gets one (`attestation_required` otherwise). */
    internal fun fetchOffline(video: WolvyVideo, ask: OfflineAsk): PlaybackData =
        withKeyRetry(video.accountId) { key -> once(video, null, ask, key) }

    /** The SDK's headers on every call to Wolvy. */
    private fun baseHeaders(): Map<String, String> =
        mapOf("X-Wolvy-Platform" to "android", "X-Wolvy-App-Id" to appId, "X-Wolvy-SDK" to sdk)

    private fun needsProvenApp(): WolvyError =
        WolvyError(WolvyError.Code.PLAYBACK_ERROR, "This app couldn't verify itself. Downloads need a verified app.", "attestation_required")

    /**
     * Wolvy's clock minus the phone's, in seconds, from the app key for [accountId] (proving the
     * app if needed); null when the app is not proven for it.
     */
    internal fun clockOffset(accountId: Long): Long? = attestor?.keyFor(accountId)?.clockOffset

    /**
     * Sends the offline report ([json], the exact body) of [accountId]'s downloads to
     * `app_offline_sync`, signed with this install's device key. Proven apps only.
     */
    @Throws(WolvyError::class)
    internal fun sync(accountId: Long, json: String): WolvyHttp.Answer {
        val body = json.toByteArray(Charsets.UTF_8)
        fun once(key: AppAttestor.AppKey?): WolvyHttp.Answer {
            if (key == null) throw attestor?.lastRefusal(accountId) ?: needsProvenApp()
            val headers = baseHeaders() + ("X-Wolvy-Device" to key.deviceId) +
                key.headers(AppSigning.PURPOSE_SYNC, body, key.deviceId, "", clock(), nonces())
            return WolvyHttp.postBytes("${apiBase.trimEnd('/')}/app_offline_sync", headers, "application/json", body)
        }
        val key = attestor?.keyFor(accountId)
        val answer = once(key)
        if (attestor == null || key == null || answer.json.optString("code") !in KEY_REFUSED) return answer
        // Wolvy no longer takes the app key: prove the app again, once.
        attestor.invalidate(key)
        return once(attestor.keyFor(accountId))
    }

    private fun withKeyRetry(accountId: Long, call: (AppAttestor.AppKey?) -> PlaybackData): PlaybackData {
        val key = attestor?.keyFor(accountId)
        return try {
            call(key)
        } catch (e: WolvyError) {
            // Wolvy no longer takes the app key (it ended, or the phone's clock moved since it was
            // issued): prove the app again, once.
            if (attestor == null || key == null || e.reason !in KEY_REFUSED) throw e
            attestor.invalidate(key)
            call(attestor.keyFor(accountId))
        }
    }

    /**
     * One request to app_render_video, signed with [key] when there is one. The key's timestamps
     * are on Wolvy's clock (the phone's may be off).
     */
    private fun once(video: WolvyVideo, sessionId: String?, ask: OfflineAsk?, key: AppAttestor.AppKey?): PlaybackData {
        // A download names this install's device: the id derived from its device key, which signs.
        val device = if (ask == null) null else attestor?.deviceId ?: throw needsProvenApp()
        val form = buildMap {
            put("user_id", video.accountId.toString())
            put("video_id", video.videoId)
            put("vt", video.viewerToken)
            if (!sessionId.isNullOrEmpty()) put("session_id", sessionId)
            if (ask != null) {
                put("purpose", ask.purpose)
                ask.height?.let { put("height", it.toString()) }
                ask.downloadId?.let { put("download_id", it.toString()) }
            }
        }
        // The body is built once: the signature covers these exact bytes.
        val body = WolvyHttp.formBody(form)
        // A key that cannot sign now (the Keystore failed) plays this request unproven.
        val signature = key?.let { k ->
            try {
                k.headers(AppSigning.PURPOSE_RENDER, body, device ?: "", "", clock(), nonces())
            } catch (e: Exception) {
                Log.i("WolvyPlayer", "app protection: request not signed (${e.javaClass.simpleName})")
                null
            }
        }
        val headers = buildMap {
            putAll(baseHeaders())
            if (device != null) put("X-Wolvy-Device", device)
            signature?.let { putAll(it) }
        }
        val answer = WolvyHttp.postBytes("${apiBase.trimEnd('/')}/app_render_video", headers, "application/x-www-form-urlencoded", body)
        val json = answer.json
        if (json.optString("status") != "success") {
            val code = json.optString("code").ifEmpty { null }
            // The account only allows proven apps, and Wolvy refused this app's proof: say why.
            if (code == "attestation_required") attestor?.lastRefusal(video.accountId)?.let { throw it }
            throw WolvyError.fromServer(answer.status, code, json.optString("message"))
        }
        val data = PlaybackData.fromJson(json, apiBase)
        if (key == null || signature == null || !data.attested) return data
        // The licence token is issued to this app key: every licence request is signed with it,
        // over that request's own body, with a nonce of its own.
        val tokenHash = AppSigning.sha256Hex(data.licenceToken.toByteArray(Charsets.UTF_8))
        return data.withLicenceSigner(LicenceSigner { request ->
            key.headers(AppSigning.PURPOSE_LICENCE, request, "", tokenHash, clock(), nonces())
        })
    }
}
