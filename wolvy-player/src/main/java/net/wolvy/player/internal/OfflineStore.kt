package net.wolvy.player.internal

import android.util.AtomicFile
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * One download on this phone, as the SDK keeps it between runs. The media itself is in the
 * Media3 download cache; this holds what Wolvy answered and what is still to report.
 */
internal class OfflineRecord(
    val videoId: String,
    val accountId: Long,
    /** The last viewer token that allowed downloads: used again for a renewal while it is valid. */
    var viewerToken: String,
    /** The download's id on Wolvy. */
    val downloadId: Long,
    /** Signs this download's reports (`app_offline_sync`). Derived by the server, given only here. */
    val reportKey: String,
    /** The licence's life in seconds, and when it was fetched and ends (Unix seconds). */
    var seconds: Long,
    var licensedAt: Long,
    var expiresAt: Long,
    val tier: String?,
    val height: Int,
    /** The manifest without its token: the cache key of the download and of every offline play. */
    val manifestUri: String,
    /** The downloaded renditions: period, adaptation set, representation. */
    val streamKeys: List<IntArray>,
    /** The stored Widevine licence (key set id). */
    var keySetId: ByteArray?,
    /** The rendition's Widevine init data, to fetch a renewed licence without the network manifest. */
    val drm: List<SchemeRecord>,
    /** The CDN token and session the download requests carry (refreshed when the token ends). */
    var cdnToken: String?,
    var cdnExp: Long?,
    var sessionId: String?,
    /** What the player shows offline: title, duration, poster, captions, chapters, watermark, colour. */
    val meta: JSONObject,
    /** "active", "revoked" (by the account, or the right ended) or "deleted" (report pending). */
    var status: String,
    /** Why it was revoked or failed: a server code like `download_revoked`. */
    var reason: String?,
    val plays: MutableList<OfflinePlay>,
    /** Caption languages saved next to the media. */
    val captionLanguages: MutableList<String>,
    val createdAt: Long,
) {
    class SchemeRecord(val uuid: String, val mimeType: String?, val data: ByteArray)

    val active: Boolean get() = status == STATUS_ACTIVE

    /** The viewer this download was made for (Wolvy's `viewer_id` in the download's answer). */
    val viewerId: String? get() = meta.optString("viewer_id").ifEmpty { null }

    fun toJson(): JSONObject = JSONObject().apply {
        put("video_id", videoId)
        put("account_id", accountId)
        put("viewer_token", viewerToken)
        put("download_id", downloadId)
        put("report_key", reportKey)
        put("seconds", seconds)
        put("licensed_at", licensedAt)
        put("expires_at", expiresAt)
        put("tier", tier ?: JSONObject.NULL)
        put("height", height)
        put("manifest_uri", manifestUri)
        put("stream_keys", JSONArray().apply { streamKeys.forEach { k -> put(JSONArray().put(k[0]).put(k[1]).put(k[2])) } })
        put("key_set_id", keySetId?.let { AppSigning.b64url(it) } ?: JSONObject.NULL)
        put("drm", JSONArray().apply {
            drm.forEach { s ->
                put(JSONObject().put("uuid", s.uuid).put("mime", s.mimeType ?: JSONObject.NULL).put("data", AppSigning.b64url(s.data)))
            }
        })
        put("cdn_token", cdnToken ?: JSONObject.NULL)
        put("cdn_exp", cdnExp ?: JSONObject.NULL)
        put("session_id", sessionId ?: JSONObject.NULL)
        put("meta", meta)
        put("status", status)
        put("reason", reason ?: JSONObject.NULL)
        put("plays", JSONArray().apply { plays.forEach { put(it.toJson()) } })
        put("captions", JSONArray(captionLanguages))
        put("created_at", createdAt)
    }

    companion object {
        const val STATUS_ACTIVE: String = "active"
        const val STATUS_REVOKED: String = "revoked"
        const val STATUS_DELETED: String = "deleted"

        private fun JSONObject.str(name: String): String? = if (isNull(name)) null else optString(name).ifEmpty { null }

        fun fromJson(o: JSONObject): OfflineRecord? {
            val videoId = o.str("video_id") ?: return null
            val reportKey = o.str("report_key") ?: return null
            val status = o.str("status") ?: STATUS_ACTIVE
            // A deleted record of a download that never got its media has no manifest: it is
            // kept, as its report frees the viewer's device on Wolvy.
            val manifest = o.str("manifest_uri") ?: if (status == STATUS_DELETED) "" else return null
            val keys = o.optJSONArray("stream_keys") ?: JSONArray()
            val drm = o.optJSONArray("drm") ?: JSONArray()
            val plays = o.optJSONArray("plays") ?: JSONArray()
            val captions = o.optJSONArray("captions") ?: JSONArray()
            return OfflineRecord(
                videoId = videoId,
                accountId = o.optLong("account_id"),
                viewerToken = o.optString("viewer_token"),
                downloadId = o.optLong("download_id"),
                reportKey = reportKey,
                seconds = o.optLong("seconds"),
                licensedAt = o.optLong("licensed_at"),
                expiresAt = o.optLong("expires_at"),
                tier = o.str("tier"),
                height = o.optInt("height"),
                manifestUri = manifest,
                streamKeys = (0 until keys.length()).mapNotNull { i ->
                    keys.optJSONArray(i)?.takeIf { it.length() == 3 }?.let { intArrayOf(it.optInt(0), it.optInt(1), it.optInt(2)) }
                },
                keySetId = o.str("key_set_id")?.let { Base64Lenient.decode(it) },
                drm = (0 until drm.length()).mapNotNull { i ->
                    val s = drm.optJSONObject(i) ?: return@mapNotNull null
                    val data = s.str("data")?.let { Base64Lenient.decode(it) } ?: return@mapNotNull null
                    SchemeRecord(s.optString("uuid"), s.str("mime"), data)
                },
                cdnToken = o.str("cdn_token"),
                cdnExp = if (o.isNull("cdn_exp") || !o.has("cdn_exp")) null else o.optLong("cdn_exp"),
                sessionId = o.str("session_id"),
                meta = o.optJSONObject("meta") ?: JSONObject(),
                status = status,
                reason = o.str("reason"),
                plays = (0 until plays.length()).mapNotNull { i -> plays.optJSONObject(i)?.let { OfflinePlay.fromJson(it) } }.toMutableList(),
                captionLanguages = (0 until captions.length()).mapNotNull { i -> captions.optString(i).ifEmpty { null } }.toMutableList(),
                createdAt = o.optLong("created_at"),
            )
        }

        /** The whole store as one JSON document: `{"version": 1, "downloads": [...]}`. */
        fun encode(records: Collection<OfflineRecord>): String =
            JSONObject().put("version", 1).put("downloads", JSONArray().apply { records.forEach { put(it.toJson()) } }).toString()

        fun decode(text: String): List<OfflineRecord> {
            val list = try { JSONObject(text).optJSONArray("downloads") } catch (e: Exception) { null } ?: return emptyList()
            return (0 until list.length()).mapNotNull { i -> list.optJSONObject(i)?.let { fromJson(it) } }
        }
    }
}

/**
 * The records in one file written atomically. Thread-safe. A download is found by its video id;
 * a deleted one waiting to be reported is kept apart (by its download id), so the same video can
 * be downloaded again before that report has gone.
 */
internal class OfflineStore(dir: File) {
    private val file = AtomicFile(File(dir, "downloads.json"))
    private val records = LinkedHashMap<String, OfflineRecord>()

    private fun keyOf(r: OfflineRecord) =
        if (r.status == OfflineRecord.STATUS_DELETED) "deleted:${r.downloadId}" else r.videoId

    init {
        val text = try {
            file.baseFile.takeIf { it.exists() }?.let { file.readFully().toString(Charsets.UTF_8) }
        } catch (e: Exception) {
            Log.w("WolvyPlayer", "offline downloads: the list could not be read", e)
            null
        }
        text?.let { OfflineRecord.decode(it).forEach { r -> records[keyOf(r)] = r } }
    }

    /** The download of [videoId] (active or revoked), not a deleted one. */
    @Synchronized fun get(videoId: String): OfflineRecord? = records[videoId]

    /** Every record, deleted ones waiting to be reported included. */
    @Synchronized fun all(): List<OfflineRecord> = records.values.toList()

    /** Active and revoked downloads: what the app lists. */
    @Synchronized fun downloads(): List<OfflineRecord> = records.values.filter { it.status != OfflineRecord.STATUS_DELETED }

    @Synchronized fun put(record: OfflineRecord) {
        records[keyOf(record)] = record
        save()
    }

    /** Takes [record] off the list for good (reported, or nothing left to report). */
    @Synchronized fun drop(record: OfflineRecord) {
        if (records.remove(keyOf(record)) != null) save()
    }

    /** The download of [videoId] becomes a deleted record waiting for its report. */
    @Synchronized fun markDeleted(videoId: String): OfflineRecord? {
        val r = records.remove(videoId) ?: return null
        r.status = OfflineRecord.STATUS_DELETED
        r.keySetId = null
        r.plays.forEach { it.open = false }
        records[keyOf(r)] = r
        save()
        return r
    }

    /** Changes a record in place and saves; returns false when it is no longer kept. */
    @Synchronized fun update(record: OfflineRecord, change: (OfflineRecord) -> Unit): Boolean {
        if (records[keyOf(record)] !== record) return false
        change(record)
        save()
        return true
    }

    /**
     * [update], only while [record] is still the active download of its video: not removed
     * ([markDeleted]) or revoked meanwhile. Returns false otherwise, and changes nothing.
     */
    @Synchronized fun updateIfActive(record: OfflineRecord, change: (OfflineRecord) -> Unit): Boolean {
        if (records[keyOf(record)] !== record || !record.active) return false
        change(record)
        save()
        return true
    }

    @Synchronized fun save() {
        val out = try { file.startWrite() } catch (e: Exception) {
            Log.w("WolvyPlayer", "offline downloads: the list could not be written", e)
            return
        }
        try {
            out.write(OfflineRecord.encode(records.values).toByteArray(Charsets.UTF_8))
            file.finishWrite(out)
        } catch (e: Exception) {
            file.failWrite(out)
            Log.w("WolvyPlayer", "offline downloads: the list could not be written", e)
        }
    }
}
