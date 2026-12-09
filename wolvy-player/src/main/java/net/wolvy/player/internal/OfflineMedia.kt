package net.wolvy.player.internal

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.media.MediaDrm
import android.net.Uri
import android.os.Build
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.DrmInitData
import androidx.media3.common.Format
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.DatabaseProvider
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.NoOpCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.exoplayer.drm.DefaultDrmSessionManager
import androidx.media3.exoplayer.drm.DrmSessionEventListener
import androidx.media3.exoplayer.drm.FrameworkMediaDrm
import androidx.media3.exoplayer.drm.OfflineLicenseHelper
import androidx.media3.exoplayer.offline.DefaultDownloadIndex
import androidx.media3.exoplayer.offline.DefaultDownloaderFactory
import androidx.media3.exoplayer.offline.DownloadManager
import net.wolvy.player.BuildConfig
import net.wolvy.player.PlaybackData
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * The Media3 side of offline downloads, one per process: the download cache, the [DownloadManager]
 * that fills it, and the Widevine licence helper. Downloads ask the CDN with the stable manifest
 * address (no token in it, so the cache keys never change) and carry the CDN token in headers,
 * which the CDN accepts as well as the query. Those headers go to the CDN only, on every redirect
 * hop too ([CdnHttpDataSource]).
 *
 * Everything (the media, the list of downloads, the download index and cache database) is in the
 * app's no-backup storage: removed with the app, never in Auto Backup or a device transfer (a
 * downloaded video plays only on the phone that downloaded it, and gigabytes of media would push
 * the app's backup over its size limit). The download index is the SDK's own table, apart from
 * any Media3 downloads of the app itself.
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

        fun dir(context: Context): File = File(context.applicationContext.noBackupFilesDir, "wolvy-offline")

        /** Where pre-release builds kept downloads (backed-up storage): deleted, never read. */
        private fun legacyDir(context: Context): File = File(context.applicationContext.filesDir, "wolvy-offline")

        /** True once this app has downloaded something: playback then looks for a local copy. */
        fun used(context: Context): Boolean = File(dir(context), "downloads.json").exists()

        /** `https://{server}.wolvy-cdn.net/{account}/{video}/dash/manifest.mpd`, without the token. */
        fun manifestUri(serverId: String, accountId: Long, videoId: String): String {
            require(PlaybackData.validServerId(serverId)) { "not a media server id" }
            return "https://$serverId.${PlaybackData.CDN_DOMAIN}/$accountId/$videoId/dash/manifest.mpd"
        }
    }

    /**
     * Media3's database (the download index and the cache index) in a file of the SDK's own, in
     * no-backup storage. SQLiteOpenHelper takes an absolute path as the name. The tables keep
     * their own versions, as with Media3's StandaloneDatabaseProvider.
     */
    private class OfflineDatabase(context: Context, file: File) :
        SQLiteOpenHelper(context, file.absolutePath, null, 1), DatabaseProvider {
        override fun onCreate(db: SQLiteDatabase) {}
        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {}
        override fun onDowngrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {}
    }

    val dir: File = dir(context).also { it.mkdirs() }
    private val database: DatabaseProvider = OfflineDatabase(context, File(dir, "media.db"))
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

    /** Every download request to the CDN gets its video's CDN headers, found by the path. */
    private val withCdnHeaders = CdnHttpDataSource.Factory(userAgent) { url ->
        val path = url.path ?: ""
        cdn.entries.firstOrNull { path.startsWith(it.key) }?.value
    }

    val downloadManager: DownloadManager = DownloadManager(
        context,
        DefaultDownloadIndex(database, "wolvy"),
        DefaultDownloaderFactory(
            CacheDataSource.Factory().setCache(cache).setUpstreamDataSourceFactory(withCdnHeaders),
            Executors.newFixedThreadPool(2),
        ),
    ).apply {
        maxParallelDownloads = 2
        minRetryCount = 3
    }

    init {
        // Pre-release builds kept downloads in backed-up storage: remove that folder (only ours).
        val legacy = legacyDir(context)
        if (legacy.exists()) {
            Thread({ legacy.deleteRecursively() }, "wolvy-offline-cleanup").apply { isDaemon = true }.start()
        }
    }

    /** The network, with one video's CDN headers (sent to the CDN only): reads the manifest before a download. */
    fun network(headers: Map<String, String>): DataSource.Factory =
        CdnHttpDataSource.Factory(userAgent) { headers }

    /** The cache only: an offline play never reaches the network, even when the phone is online. */
    fun readOnly(): DataSource.Factory = CacheDataSource.Factory()
        .setCache(cache)
        .setUpstreamDataSourceFactory(null)
        .setCacheWriteDataSinkFactory(null)

    /**
     * Fetches a persistent Widevine licence for [format] (its DRM init data) from [licenceUrl].
     * A proven app's [signer] signs each key request as it is made (its body and a new nonce).
     * Returns the key set id.
     */
    fun downloadLicence(licenceUrl: String, headers: Map<String, String>, signer: LicenceSigner?, format: Format): ByteArray {
        val callback = SignedDrmCallback(licenceUrl, true, headers, signer, DefaultHttpDataSource.Factory().setUserAgent(userAgent))
        val helper = OfflineLicenseHelper(
            DefaultDrmSessionManager.Builder()
                .setUuidAndExoMediaDrmProvider(WIDEVINE, FrameworkMediaDrm.DEFAULT_PROVIDER)
                .build(callback),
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
     * smaller of licence and playback time), or null when the module can't say. A count the
     * module leaves out is not taken as zero. No network.
     */
    fun secondsLeft(keySetId: ByteArray): Long? {
        val helper = OfflineLicenseHelper.newWidevineInstance(
            "https://wolvy.net/api/process_videos/widevine", true,
            DefaultHttpDataSource.Factory().setUserAgent(userAgent), DrmSessionEventListener.EventDispatcher(),
        )
        return try {
            val left = helper.getLicenseDurationRemainingSec(keySetId)
            OfflineRules.secondsLeft(left.first, left.second, C.TIME_UNSET)
        } catch (e: Exception) {
            Log.i(TAG, "offline licence unreadable: ${e.javaClass.simpleName}")
            null
        } finally {
            helper.release()
        }
    }

    /**
     * Removes a stored licence from this phone only (Android 10+). The viewer's device is freed on
     * Wolvy by the report (see WolvyDownloads.report).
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
