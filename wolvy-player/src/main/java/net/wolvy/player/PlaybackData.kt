package net.wolvy.player

import net.wolvy.player.internal.LicenceSigner
import net.wolvy.player.internal.WolvyHttp
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.net.URLEncoder

/**
 * Everything the player needs to play one video, as the playback endpoint answers it.
 *
 * A custom [PlaybackSource] builds it with [fromJson] from an answer of the same shape.
 */
public class PlaybackData internal constructor(
    /** The playback session. Sent on every media request (X-CDN-Session), and back when asking again. */
    public val sessionId: String?,
    /** The licence token, valid [licenceTokenTtlSeconds] seconds. Not readable outside the SDK, so it cannot end up in an app's logs. */
    internal val licenceToken: String,
    public val licenceTokenTtlSeconds: Int,
    /** Where the Widevine licence is requested, with the token. */
    internal val licenceUrl: String,
    /** The media server, e.g. "25001": letters, digits and hyphens, at most 63. */
    public val serverId: String,
    internal val cdnToken: String?,
    internal val cdnExpires: Long?,
    public val poster: String?,
    public val duration: Double?,
    public val captions: List<CaptionTrack>,
    public val chapters: List<Chapter>,
    public val moments: List<Moment>,
    /** The account's player colour as 0xRRGGBB with full alpha, or null. */
    public val playerColor: Int?,
    /** The verified viewer id from the token, for the watermark. */
    public val viewerId: String?,
    public val watermark: WatermarkConfig,
    /** App-Only is on for the account: a software-DRM device gets no keys (unless [attested]). */
    public val appOnly: Boolean,
    /**
     * The app proved itself to Wolvy (app protection): it is treated like Wolvy Player, and its
     * licence requests are signed with its device key.
     */
    public val attested: Boolean = false,
    /** Sent as they are with every licence request (a custom source's own headers). */
    internal val licenceHeaders: Map<String, String>,
    /** A download or a renewal (`purpose` download or renew): what Wolvy granted. */
    internal val offline: OfflineGrant?,
    /** A download: what the phone keeps to play it offline (no tokens). */
    internal val meta: JSONObject?,
    /** A proven app: signs each licence request, with the app key the licence token was issued to. */
    internal val licenceSigner: LicenceSigner? = null,
) {
    init {
        if (!validServerId(serverId)) {
            throw WolvyError(WolvyError.Code.PLAYBACK_ERROR, "The playback answer names no valid media server.", "bad_answer")
        }
        // Values that go into request headers must not be able to add a line of their own.
        val headerValues = listOfNotNull(cdnToken, sessionId) + licenceHeaders.keys + licenceHeaders.values
        if (headerValues.any { !WolvyHttp.headerSafe(it) }) {
            throw WolvyError(WolvyError.Code.PLAYBACK_ERROR, "The playback answer has a value that cannot be sent.", "bad_answer")
        }
    }

    /** For a custom [PlaybackSource]; most build it with [fromJson]. */
    public constructor(
        sessionId: String?,
        licenceToken: String,
        licenceTokenTtlSeconds: Int,
        licenceUrl: String,
        serverId: String,
        cdnToken: String?,
        cdnExpires: Long?,
        poster: String?,
        duration: Double?,
        captions: List<CaptionTrack>,
        chapters: List<Chapter>,
        moments: List<Moment>,
        playerColor: Int?,
        viewerId: String?,
        watermark: WatermarkConfig,
        appOnly: Boolean,
        attested: Boolean = false,
        licenceHeaders: Map<String, String> = emptyMap(),
    ) : this(
        sessionId, licenceToken, licenceTokenTtlSeconds, licenceUrl, serverId, cdnToken, cdnExpires, poster,
        duration, captions, chapters, moments, playerColor, viewerId, watermark, appOnly, attested, licenceHeaders,
        null, null,
    )

    /** The same data, its licence requests signed by a proven app. */
    internal fun withLicenceSigner(signer: LicenceSigner): PlaybackData = PlaybackData(
        sessionId, licenceToken, licenceTokenTtlSeconds, licenceUrl, serverId, cdnToken, cdnExpires, poster,
        duration, captions, chapters, moments, playerColor, viewerId, watermark, appOnly, attested, licenceHeaders,
        offline, meta, signer,
    )

    /** The headers of one licence request with [body] (the DRM key request): static, then signed. */
    internal fun licenceRequestHeaders(body: ByteArray): Map<String, String> =
        licenceHeaders + (licenceSigner?.headers(body) ?: emptyMap())

    /** The `offline` object of a download or renewal answer. Times in Unix seconds. */
    internal class OfflineGrant(
        val downloadId: Long,
        val seconds: Long,
        val expiresAt: Long,
        val tier: String?,
        val reportKey: String,
        val devicesLimit: Int,
        val devicesUsed: Int,
    )

    /** Headers for requests to the CDN ([isCdnHost]) only. */
    internal val cdnHeaders: Map<String, String>
        get() = buildMap {
            if (!cdnToken.isNullOrEmpty()) {
                put("X-CDN-Token", cdnToken)
                cdnExpires?.let { put("X-CDN-Exp", it.toString()) }
            }
            if (!sessionId.isNullOrEmpty()) put("X-CDN-Session", sessionId)
        }

    /** The DASH manifest of [video] on this media server (with the CDN token). */
    internal fun manifestUrl(video: WolvyVideo): String {
        val q = if (!cdnToken.isNullOrEmpty()) "?token=${enc(cdnToken)}&exp=${cdnExpires ?: ""}" else ""
        return "https://$serverId.$CDN_DOMAIN/${video.accountId}/${video.videoId}/dash/manifest.mpd$q"
    }

    /** The WebVTT file of one caption language. */
    public fun captionUrl(video: WolvyVideo, language: String): String =
        "https://$serverId.$CDN_DOMAIN/${video.accountId}/${video.videoId}/captions/${enc(language)}.vtt"

    public companion object {
        public const val CDN_DOMAIN: String = "wolvy-cdn.net"
        public const val DEFAULT_API_BASE: String = "https://wolvy.net/api"

        private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

        private val SERVER_ID = Regex("^[A-Za-z0-9-]{1,63}$")

        /** A media server id is one DNS label: it becomes `{id}.wolvy-cdn.net`. */
        internal fun validServerId(id: String): Boolean = SERVER_ID.matches(id)

        /**
         * Whether a request goes to Wolvy's CDN (https, a host under `.wolvy-cdn.net`): only those
         * requests carry the CDN headers, whatever addresses a manifest names.
         */
        internal fun isCdnHost(scheme: String?, host: String?): Boolean =
            scheme.equals("https", ignoreCase = true) && host != null && host.lowercase().endsWith(".$CDN_DOMAIN")

        internal fun isCdnUrl(url: String): Boolean {
            val u = try { URI(url) } catch (e: Exception) { return false }
            return isCdnHost(u.scheme, u.host)
        }

        /** True when [v] (a JSON value, nested objects and arrays included) holds no NaN or infinite number. */
        internal fun finiteJson(v: Any?): Boolean = when (v) {
            is Double -> v.isFinite()
            is Float -> v.isFinite()
            is JSONObject -> v.keys().asSequence().all { finiteJson(v.opt(it)) }
            is JSONArray -> (0 until v.length()).all { finiteJson(v.opt(it)) }
            else -> true
        }

        /**
         * Reads an answer of the playback endpoint (`app_render_video`, or `mobile_render_video`
         * for Wolvy Player). [apiBase] is where the licence proxy lives.
         *
         * @throws WolvyError when a required field is missing.
         */
        @JvmStatic
        @JvmOverloads
        public fun fromJson(json: JSONObject, apiBase: String = DEFAULT_API_BASE): PlaybackData {
            val token = json.optString("token")
            val server = json.optString("server_id")
            if (token.isEmpty() || server.isEmpty()) {
                throw WolvyError(WolvyError.Code.FAILED, "The playback answer has no licence token or media server.", "bad_answer")
            }
            if (!validServerId(server)) {
                throw WolvyError(WolvyError.Code.PLAYBACK_ERROR, "The playback answer names no valid media server.", "bad_answer")
            }
            return parse(json, token, "${apiBase.trimEnd('/')}/process_videos/widevine?token=${enc(token)}", server)
        }

        /** The fields of a download's answer the phone keeps: no token, no session, no report key. */
        private val META_FIELDS = listOf(
            "title", "poster", "server_id", "duration", "captions", "chapters", "moments", "player_color",
            "viewer_id", "watermark", "app_only_l3", "attested",
        )

        /**
         * What a downloaded video plays with: the kept metadata, no licence token (the licence is
         * stored on the phone) and no CDN token (the media is read from the download cache).
         */
        internal fun local(meta: JSONObject): PlaybackData =
            parse(meta, licenceToken = "", licenceUrl = "", server = meta.optString("server_id"), local = true)

        private fun parse(json: JSONObject, licenceToken: String, licenceUrl: String, server: String, local: Boolean = false): PlaybackData {
            val wm = json.optJSONObject("watermark")
            val off = if (local) null else json.optJSONObject("offline")
            val grant = off?.let {
                val id = it.optLong("download_id")
                val key = it.optString("report_key")
                if (id <= 0 || key.isEmpty()) {
                    throw WolvyError(WolvyError.Code.FAILED, "The download answer has no download id or report key.", "bad_answer")
                }
                val devices = it.optJSONObject("devices")
                OfflineGrant(
                    downloadId = id,
                    seconds = it.optLong("seconds"),
                    expiresAt = it.optLong("expires_at"),
                    tier = it.optString("tier").ifEmpty { null },
                    reportKey = key,
                    devicesLimit = devices?.optInt("limit") ?: 0,
                    devicesUsed = devices?.optInt("used") ?: 0,
                )
            }
            return PlaybackData(
                sessionId = if (local) null else json.optString("session_id").ifEmpty { null },
                licenceToken = licenceToken,
                licenceTokenTtlSeconds = json.optInt("expires_in", 300).takeIf { it > 0 } ?: 300,
                licenceUrl = licenceUrl,
                serverId = server,
                cdnToken = if (local) null else json.optString("cdn_token").ifEmpty { null },
                cdnExpires = if (!local && json.has("cdn_exp") && !json.isNull("cdn_exp")) json.optLong("cdn_exp") else null,
                poster = json.optString("poster").ifEmpty { null },
                duration = json.optString("duration").toDoubleOrNull()?.takeIf { it.isFinite() && it > 0 },
                captions = list(json.optJSONArray("captions")) {
                    val lang = it.optString("language_code")
                    if (lang.isEmpty()) null else CaptionTrack(lang, it.optString("label").ifEmpty { lang })
                },
                chapters = list(json.optJSONArray("chapters")) {
                    val start = it.optDouble("start", 0.0)
                    val end = it.optDouble("end", 0.0)
                    if (start.isFinite() && end.isFinite()) Chapter(start, end, it.optString("title")) else null
                }.sortedBy { it.start },
                moments = list(json.optJSONArray("moments")) {
                    val at = it.optDouble("timestamp", 0.0)
                    if (at.isFinite()) Moment(at, it.optString("label")) else null
                },
                playerColor = color(json.optString("player_color")),
                viewerId = json.optString("viewer_id").ifEmpty { null },
                watermark = WatermarkConfig(
                    enabled = wm?.optBoolean("enabled") ?: false,
                    mode = wm?.optString("mode")?.ifEmpty { null } ?: "moving",
                    position = wm?.optString("position")?.ifEmpty { null } ?: "bottom-right",
                    opacity = (wm?.optInt("opacity", 40) ?: 40).coerceIn(0, 100),
                ),
                appOnly = json.optBoolean("app_only_l3"),
                attested = json.optBoolean("attested"),
                licenceHeaders = emptyMap(),
                offline = grant,
                meta = if (grant == null) null else JSONObject().also { m ->
                    META_FIELDS.forEach { f ->
                        val v = json.opt(f) ?: return@forEach
                        // Kept on the phone as JSON, which has no NaN or infinity.
                        if (!finiteJson(v)) {
                            throw WolvyError(WolvyError.Code.PLAYBACK_ERROR, "The download answer has a number that is not valid.", "bad_answer")
                        }
                        m.put(f, v)
                    }
                },
            )
        }

        private fun <T> list(a: JSONArray?, item: (JSONObject) -> T?): List<T> {
            if (a == null) return emptyList()
            return (0 until a.length()).mapNotNull { i -> a.optJSONObject(i)?.let(item) }
        }

        private fun color(hex: String?): Int? {
            if (hex == null || !Regex("^#[0-9A-Fa-f]{6}$").matches(hex)) return null
            return (0xFF000000 or hex.substring(1).toLong(16)).toInt()
        }
    }
}
