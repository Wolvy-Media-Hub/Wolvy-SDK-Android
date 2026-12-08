package net.wolvy.player

import org.json.JSONArray
import org.json.JSONObject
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
    /** The media server, e.g. "25001". */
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
     * licence requests carry [licenceHeaders].
     */
    public val attested: Boolean = false,
    /** Sent with every licence request of a proven app: the licence signature made with its app key. */
    internal val licenceHeaders: Map<String, String>,
    /** A download or a renewal (`purpose` download or renew): what Wolvy granted. */
    internal val offline: OfflineGrant?,
    /** A download: what the phone keeps to play it offline (no tokens). */
    internal val meta: JSONObject?,
) {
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

    /** The same data with the licence signature of a proven app. */
    internal fun withLicenceHeaders(headers: Map<String, String>): PlaybackData = PlaybackData(
        sessionId, licenceToken, licenceTokenTtlSeconds, licenceUrl, serverId, cdnToken, cdnExpires, poster,
        duration, captions, chapters, moments, playerColor, viewerId, watermark, appOnly, attested, headers,
        offline, meta,
    )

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

    /** Headers for every request to the CDN. */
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
                duration = json.optString("duration").toDoubleOrNull()?.takeIf { it > 0 },
                captions = list(json.optJSONArray("captions")) {
                    val lang = it.optString("language_code")
                    if (lang.isEmpty()) null else CaptionTrack(lang, it.optString("label").ifEmpty { lang })
                },
                chapters = list(json.optJSONArray("chapters")) {
                    Chapter(it.optDouble("start", 0.0), it.optDouble("end", 0.0), it.optString("title"))
                }.sortedBy { it.start },
                moments = list(json.optJSONArray("moments")) {
                    Moment(it.optDouble("timestamp", 0.0), it.optString("label"))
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
                    META_FIELDS.forEach { f -> if (json.has(f)) m.put(f, json.get(f)) }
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
