package net.wolvy.player.internal

import android.content.Context
import android.media.MediaDrm
import android.net.Uri
import android.os.Build
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.DrmInitData
import androidx.media3.common.Format
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.NoOpCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.exoplayer.drm.DrmSessionEventListener
import androidx.media3.exoplayer.drm.OfflineLicenseHelper
import androidx.media3.exoplayer.offline.DownloadManager
import net.wolvy.player.BuildConfig
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * The Media3 side of offline downloads, one per process: the download cache in the app's private
 * storage (removed with the app), the [DownloadManager] that fills it, and the Widevine licence
 * helper. Downloads ask the CDN with the stable manifest address (no token in it, so the cache
 * keys never change) and carry the CDN token in headers, which the edge accepts as well as the
 * query (`context/infra-cdn-stream-worker.md`).
 */
@OptIn(UnstableApi::class)
internal class OfflineMedia private constructor(context: Context) {
    companion object {
        private const val TAG = "WolvyPlayer"
        private val WIDEVINE: UUID = C.WIDEVINE_UUID

        @Volatile private var instance: OfflineMedia? = null

        fun get(context: Context): OfflineMedia = instance ?: synchronized(this) {
            instance ?: OfflineMedia(context.applicationContext).also { instance = it }
        }

        fun dir(context: Context): File = File(context.applicationContext.filesDir, "wolvy-offline")

        /** True once this app has downloaded something: playback then looks for a local copy. */
        fun used(context: Context): Boolean = File(dir(context), "downloads.json").exists()

        /** `https://{server}.wolvy-cdn.net/{account}/{video}/dash/manifest.mpd`, without the token. */
        fun manifestUri(serverId: String, accountId: Long, videoId: String): String =
            "https://$serverId.${net.wolvy.player.PlaybackData.CDN_DOMAIN}/$accountId/$videoId/dash/manifest.mpd"
    }

    val dir: File = dir(context).also { it.mkdirs() }
    private val database = StandaloneDatabaseProvider(context)
    val cache: SimpleCache = SimpleCache(File(dir, "media"), NoOpCacheEvictor(), database)
    val userAgent: String = "wolvy-android/${BuildConfig.SDK_VERSION} (Android ${Build.VERSION.RELEASE}; ${context.packageName})"

    /** CDN headers (token, expiry, session) by "/account/video/" path prefix. */
    private val cdn = ConcurrentHashMap<String, Map<String, String>>()

    private fun key(accountId: Long, videoId: String) = "/$accountId/$videoId/"

    fun setCdnHeaders(accountId: Long, videoId: String, headers: Map<String, String>) {
        cdn[key(accountId, videoId)] = headers
    }

    fun clearCdnHeaders(accountId: Long, videoId: String) {
        cdn.remove(key(accountId, videoId))
    }

    /** Every download request gets its video's CDN headers, found by the path. */
    private val withCdnHeaders = ResolvingDataSource.Factory(DefaultHttpDataSource.Factory().setUserAgent(userAgent)) { spec ->
        val path = spec.uri.path ?: ""
        val headers = cdn.entries.firstOrNull { path.startsWith(it.key) }?.value
        if (headers.isNullOrEmpty()) spec else spec.withAdditionalHeaders(headers)
    }

    val downloadManager: DownloadManager =
        DownloadManager(context, database, cache, withCdnHeaders, Executors.newFixedThreadPool(2)).apply {
            maxParallelDownloads = 2
            minRetryCount = 3
        }

    /** The network, with one video's CDN headers: reads the manifest before a download. */
    fun network(headers: Map<String, String>): DataSource.Factory =
        DefaultHttpDataSource.Factory().setUserAgent(userAgent).setDefaultRequestProperties(headers)

    /** The cache only: an offline play never reaches the network, even when the phone is online. */
    fun readOnly(): DataSource.Factory = CacheDataSource.Factory()
        .setCache(cache)
        .setUpstreamDataSourceFactory(null)
        .setCacheWriteDataSinkFactory(null)

    /**
     * Fetches a persistent Widevine licence for [format] (its DRM init data) from [licenceUrl],
     * with a proven app's licence signature in [headers]. Returns the key set id. One billed
     * licence at Redge.
     */
    fun downloadLicence(licenceUrl: String, headers: Map<String, String>, format: Format): ByteArray {
        val helper = OfflineLicenseHelper.newWidevineInstance(
            licenceUrl, true,
            DefaultHttpDataSource.Factory().setUserAgent(userAgent).setDefaultRequestProperties(headers),
            DrmSessionEventListener.EventDispatcher(),
        )
        try {
            return helper.downloadLicense(format)
        } finally {
            helper.release()
        }
    }

    /**
     * Seconds the stored licence still plays, as the phone's DRM module counts them (the
     * smaller of licence and playback time), or null when the module can't say. No network.
     */
    fun secondsLeft(keySetId: ByteArray): Long? {
        val helper = OfflineLicenseHelper.newWidevineInstance(
            "https://wolvy.net/api/process_videos/widevine", true,
            DefaultHttpDataSource.Factory().setUserAgent(userAgent), DrmSessionEventListener.EventDispatcher(),
        )
        return try {
            val left = helper.getLicenseDurationRemainingSec(keySetId)
            minOf(left.first ?: 0L, left.second ?: 0L).coerceAtLeast(0L)
        } catch (e: Exception) {
            Log.i(TAG, "offline licence unreadable: ${e.javaClass.simpleName}")
            null
        } finally {
            helper.release()
        }
    }

    /**
     * Removes a stored licence from this phone only (Android 10+). No release request goes to the
     * licence server: Redge bills every request, and the server frees the slot on the SDK's word.
     */
    fun removeLicence(keySetId: ByteArray) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        var drm: MediaDrm? = null
        try {
            drm = MediaDrm(WIDEVINE)
            drm.removeOfflineLicense(keySetId)
        } catch (e: Exception) {
            Log.i(TAG, "offline licence not removed: ${e.javaClass.simpleName}")
        } finally {
            try { drm?.close() } catch (_: Exception) {}
        }
    }

    /** The video rendition's Widevine init data as kept in a record, back as Media3's type. */
    fun drmInitData(schemes: List<OfflineRecord.SchemeRecord>): DrmInitData? {
        val data = schemes.mapNotNull { s ->
            val uuid = try { UUID.fromString(s.uuid) } catch (e: Exception) { return@mapNotNull null }
            DrmInitData.SchemeData(uuid, s.mimeType ?: "video/mp4", s.data)
        }
        return if (data.isEmpty()) null else DrmInitData(data)
    }

    fun schemes(init: DrmInitData): List<OfflineRecord.SchemeRecord> =
        (0 until init.schemeDataCount).mapNotNull { i ->
            val s = init.get(i)
            val bytes = s.data ?: return@mapNotNull null
            OfflineRecord.SchemeRecord(s.uuid.toString(), s.mimeType, bytes)
        }

    fun captionFile(videoId: String, language: String): File =
        File(File(File(dir, "captions"), videoId), "${language.replace(Regex("[^A-Za-z0-9_-]"), "_")}.vtt")

    fun deleteCaptions(videoId: String) {
        File(File(dir, "captions"), videoId).deleteRecursively()
    }

    fun uri(s: String): Uri = Uri.parse(s)
}
