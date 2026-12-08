package net.wolvy.player.internal

import org.json.JSONObject

/**
 * The rules of offline downloads that need no Android: which rendition to download, when to
 * renew, what the tokens say, and the signed play report. Pure functions, unit-tested.
 *
 * The server side is Wolvy-Video-APIs `app_render_video.php` (purposes `download` and `renew`)
 * and `app_offline_sync.php`; the plan is `future plans/sdk-plan/phase-5-offline-downloads.md`.
 */
internal object OfflineRules {
    /** The default ceiling of [net.wolvy.player.WolvyDownloads.download]. */
    const val DEFAULT_MAX_HEIGHT: Int = 720

    /** A software-DRM phone gets the SD key only, when the account allows it at all. */
    const val SD_MAX_HEIGHT: Int = QualityPolicy.SD_MAX_HEIGHT

    /** The server's Widevine key tier of a height, as the packager splits them. Null outside 1..4320. */
    fun tier(height: Int): String? = when {
        height < 1 || height > 4320 -> null
        height <= 480 -> "SD"
        height <= 1080 -> "HD"
        else -> "UHD"
    }

    /** The tallest height to download: the app's ceiling, and never above 480 on software DRM. */
    fun heightCap(maxHeight: Int, softwareDrm: Boolean): Int =
        if (softwareDrm) minOf(maxHeight, SD_MAX_HEIGHT) else maxHeight

    class Rendition(val index: Int, val height: Int, val bitrate: Int)

    /** The tallest rendition at or under [cap]; of two the same height, the higher bitrate. */
    fun pick(renditions: List<Rendition>, cap: Int): Rendition? =
        renditions.filter { it.height in 1..cap }.maxWithOrNull(compareBy({ it.height }, { it.bitrate }))

    /**
     * Whether a licence is due for renewal: more than half of its life used. Every renewal is a
     * licence Redge bills, so a download played every day of 7 costs about two a week, not seven.
     */
    fun renewDue(licensedAt: Long, seconds: Long, now: Long): Boolean =
        seconds > 0 && now - licensedAt >= seconds / 2

    /**
     * The text a sync entry's signature covers, exactly as the server builds it
     * (Wolvy-Backend `offline_downloads.php`, `wolvy_offline_sync_message`):
     * `<download_id>|<0 or 1>|<id>,<started_at>,<seconds>,<position>;…`, plays in the order sent.
     */
    fun syncMessage(downloadId: Long, deleted: Boolean, plays: List<OfflinePlay>): String =
        "$downloadId|${if (deleted) "1" else "0"}|" +
            plays.joinToString(";") { "${it.id},${it.startedAt},${it.seconds},${it.position}" }

    /** HMAC-SHA256, hex, with the download's report key used as text, as the server does. */
    fun signature(reportKey: String, message: String): String = AppSigning.hmacHex(reportKey, message)

    /** At most this many plays per download and downloads per report (the server's limits). */
    const val SYNC_MAX_PLAYS: Int = 200
    const val SYNC_MAX_DOWNLOADS: Int = 50
}

/** One play of a downloaded video, kept on the phone until it is reported. Times in Unix seconds. */
internal class OfflinePlay(
    /** A UUID: the server stores it as `off_<id>`, so a report sent twice counts once. */
    val id: String,
    val startedAt: Long,
    /** Seconds watched, each second counted once (the web player's rule). */
    var seconds: Int,
    /** The last position, in whole seconds. */
    var position: Int,
    /** Still playing: not reported until it ends (the server keeps the first report of a play). */
    var open: Boolean,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id).put("started_at", startedAt).put("seconds", seconds).put("position", position).put("open", open)

    companion object {
        fun fromJson(o: JSONObject): OfflinePlay? {
            val id = o.optString("id")
            if (id.isEmpty()) return null
            return OfflinePlay(id, o.optLong("started_at"), o.optInt("seconds"), o.optInt("position"), o.optBoolean("open"))
        }
    }
}

/**
 * What a token's payload says. Never a verification: only Wolvy's server checks signatures. Used
 * to avoid asking for what would be refused (and billed) anyway.
 */
internal object TokenClaims {
    /** The payload of a viewer token (`payload.signature`) or a JWT (`header.payload.signature`). */
    fun payload(token: String): JSONObject? {
        val parts = token.trim().split('.')
        val part = when (parts.size) {
            2 -> parts[0]
            3 -> parts[1]
            else -> return null
        }
        return try {
            Base64Lenient.decode(part)?.toString(Charsets.UTF_8)?.let { JSONObject(it) }
        } catch (e: Exception) {
            null
        }
    }

    /**
     * Whether a viewer token allows downloads (claim `dl`: true, or a number of days). A renewal
     * with a token without it would revoke the download, so the SDK never sends one.
     */
    fun allowsDownload(viewerToken: String): Boolean {
        val dl = payload(viewerToken)?.opt("dl") ?: return false
        return when (dl) {
            is Boolean -> dl
            is Number -> dl.toDouble() >= 1
            else -> false
        }
    }

    /** The token's `exp` (Unix seconds), or null. */
    fun expiresAt(token: String): Long? = payload(token)?.optLong("exp", 0L)?.takeIf { it > 0 }

    /** A licence token's `of3`: the account lets software-DRM phones download (at 480p at most). */
    fun allowsSoftwareDrm(licenceToken: String): Boolean = when (val v = payload(licenceToken)?.opt("of3")) {
        is Boolean -> v
        is Number -> v.toInt() == 1
        else -> false
    }
}
