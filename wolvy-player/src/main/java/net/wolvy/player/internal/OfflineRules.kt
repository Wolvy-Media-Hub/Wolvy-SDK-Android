package net.wolvy.player.internal

import org.json.JSONObject

/**
 * The rules of offline downloads that need no Android: which rendition to download, when to
 * renew, what the tokens say, and the signed play report. Pure functions, unit-tested.
 *
 * The server answers the purposes `download` and `renew` of the app playback endpoint and takes
 * the play reports.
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
     * Whether a licence is due for renewal: more than half of its life used.
     */
    fun renewDue(licensedAt: Long, seconds: Long, now: Long): Boolean =
        seconds > 0 && now - licensedAt >= seconds / 2

    /**
     * Seconds a stored licence still plays, from the DRM module's two counts (licence time and
     * playback time; [unset] for a count the module leaves out): the smaller of the counts it
     * gives, never below zero, or null when it gives neither (the phone's clock then decides). A
     * count left out is unknown, not zero: the module itself still refuses an ended licence.
     */
    fun secondsLeft(licence: Long?, playback: Long?, unset: Long): Long? =
        listOfNotNull(licence, playback).filter { it != unset }.minOrNull()?.coerceAtLeast(0L)

    /**
     * The text a sync entry's signature covers, exactly as the server builds it:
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

    /**
     * Whether [viewerToken] is for the viewer a download was made for ([storedViewerId], the
     * viewer id Wolvy answered with the download). Compared as Wolvy compares a download's viewer:
     * ASCII letters in either case. A token that names no viewer, or a download without one, is
     * never a match: the video then streams.
     */
    fun sameViewer(viewerToken: String, storedViewerId: String?): Boolean {
        if (storedViewerId.isNullOrEmpty()) return false
        val vid = TokenClaims.viewerId(viewerToken) ?: return false
        return asciiLower(vid) == asciiLower(storedViewerId)
    }

    private fun asciiLower(s: String) = String(CharArray(s.length) { i -> s[i].let { c -> if (c in 'A'..'Z') c + 32 else c } })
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
 * to avoid asking for what would be refused anyway.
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
     * Whether a viewer token allows downloads, by Wolvy's rule: claim `dl` is `true` or a whole
     * number of days from 1 to 30. Anything else is no download right, as on the server: a
     * renewal with such a token would revoke the download, so the SDK never sends one.
     */
    fun allowsDownload(viewerToken: String): Boolean {
        val dl = payload(viewerToken)?.opt("dl") ?: return false
        return when (dl) {
            is Boolean -> dl
            is Number -> dl.toDouble().let { d -> d.isFinite() && d == Math.floor(d) && d >= 1 && d <= MAX_DOWNLOAD_DAYS }
            else -> false
        }
    }

    /** The most days a viewer token's `dl` may give. */
    private const val MAX_DOWNLOAD_DAYS = 30.0

    /**
     * The viewer a viewer token names (claim `vid`), as text the way Wolvy's server reads it (a
     * whole number becomes its digits); null when the token names none.
     */
    fun viewerId(viewerToken: String): String? {
        val id = when (val v = payload(viewerToken)?.opt("vid")) {
            is String -> v
            is Int, is Long, is java.math.BigInteger -> v.toString()
            is Number -> v.toDouble().takeIf { it.isFinite() && it == Math.floor(it) && Math.abs(it) < 1e15 }?.toLong()?.toString()
            else -> null
        }
        return id?.takeIf { it.isNotEmpty() }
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
