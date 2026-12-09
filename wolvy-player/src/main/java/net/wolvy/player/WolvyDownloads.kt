package net.wolvy.player

import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.StreamKey
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.dash.DashUtil
import androidx.media3.exoplayer.offline.Download
import androidx.media3.exoplayer.offline.DownloadManager
import androidx.media3.exoplayer.offline.DownloadRequest
import androidx.media3.exoplayer.offline.DownloadService
import net.wolvy.player.internal.Limits
import net.wolvy.player.internal.OfflineMedia
import net.wolvy.player.internal.OfflinePlay
import net.wolvy.player.internal.OfflineRecord
import net.wolvy.player.internal.OfflineReport
import net.wolvy.player.internal.OfflineRules
import net.wolvy.player.internal.OfflineStore
import net.wolvy.player.internal.PlaybackFetcher
import net.wolvy.player.internal.Scrub
import net.wolvy.player.internal.ScrubbedCause
import net.wolvy.player.internal.TokenClaims
import net.wolvy.player.internal.TokenProviders
import net.wolvy.player.internal.WidevineLevel
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Offline downloads: a viewer downloads a video in your app and watches it without a connection
 * until its licence ends. The video stays encrypted in the app's private storage (not in backups),
 * plays only on this phone and only for the viewer it was downloaded for, and [WolvyPlayer.load]
 * plays the local copy by itself. Call [removeAll] when the viewer signs out.
 *
 * Wolvy decides, never the app: the account turns offline on (dashboard), the viewer token must
 * allow it (`allow_download` on `POST /v1/videos/{id}/playback-tokens`), only apps that pass app
 * protection can download, and a viewer can hold downloads on a limited number of devices. A
 * software-DRM phone (Widevine L3) is refused unless the account allows it, and then gets 480p.
 *
 * ```
 * val downloads = WolvyDownloads.get(context)
 * downloads.tokenProvider = ViewerTokenProvider { video -> myServer.viewerToken(video.videoId, download = true) }
 * downloads.addListener(object : WolvyDownloadListener {
 *     override fun onDownloadState(download: WolvyDownload) = refreshList()
 * })
 * downloads.download(WolvyVideo(videoId, accountId, tokenWithAllowDownload))
 * ```
 *
 * Declare [WolvyDownloadService] in your manifest first. Licences last the account's days (7 by
 * default) from the download; while the phone is online the SDK renews it, with a fresh token from
 * [tokenProvider] when needed, so an active viewer never sees an expiry.
 * Plays of downloaded videos are reported to Wolvy's analytics when the phone is online.
 *
 * Call it from the main thread. One per app: [get].
 */
@OptIn(UnstableApi::class)
public class WolvyDownloads private constructor(context: Context) {

    public companion object {
        private const val TAG = "WolvyPlayer"
        private const val PREFS = "net.wolvy.player.offline"
        private const val STOP_PAUSED = 1
        /** How long to wait between two automatic sync-and-renew runs. */
        private const val MAINTENANCE_GAP_MS = 60_000L
        /** Kept plays per download while offline; the oldest go first beyond this. */
        private const val MAX_KEPT_PLAYS = 2_000

        // Holds the application context only.
        @SuppressLint("StaticFieldLeak")
        @Volatile private var instance: WolvyDownloads? = null
        @Volatile private var sdkHeader: String? = null

        /** The app's downloads. The first call must be on the main thread. */
        @JvmStatic
        public fun get(context: Context): WolvyDownloads = instance ?: synchronized(this) {
            instance ?: WolvyDownloads(context.applicationContext).also { instance = it; it.start() }
        }

        /**
         * For the Flutter and React Native wrappers: the X-Wolvy-SDK header to send (like
         * `wolvy-flutter/1.0.0+android.1.0.0`). Call before the first [get].
         */
        @JvmStatic
        public fun setSdkHeader(sdk: String) {
            sdkHeader = sdk
        }

        /** The instance, only when this app has ever downloaded: streaming-only apps never open the cache. */
        internal fun existing(context: Context): WolvyDownloads? =
            instance ?: if (OfflineMedia.used(context)) get(context) else null

        /**
         * What a download whose licence ended does, after a renewal was tried ([renewal], null
         * when the phone is offline): play it (renewed), wait for the network, or stream instead
         * when Wolvy would not renew it for another reason (no token that allows downloads, the
         * right ended, the download was revoked…). Streaming then fails with its own error if
         * Wolvy refuses that too.
         */
        internal fun whenEnded(online: Boolean, renewal: Renewal?): Ended = when {
            !online || renewal == null -> Ended.EXPIRED
            renewal == Renewal.RENEWED -> Ended.PLAY
            renewal == Renewal.NETWORK -> Ended.EXPIRED
            else -> Ended.STREAM
        }

        /**
         * A failed licence request of a download: `network` when it never reached the licence
         * server ([offline]), otherwise `licence_refused`, on any device. (A software-DRM phone
         * the account does not allow is stopped before the request, with `hardware_drm_required`.)
         */
        internal fun licenceError(offline: Boolean, httpStatus: Int?, summary: String): WolvyError =
            if (offline) {
                WolvyError(WolvyError.Code.NETWORK_ERROR, "The licence could not be fetched.", "network", ScrubbedCause(summary))
            } else {
                WolvyError(WolvyError.Code.PLAYBACK_ERROR, "The licence was refused.", "licence_refused",
                    ScrubbedCause(httpStatus?.let { "HTTP $it" } ?: summary))
            }
    }

    private val app = context
    private val main = Handler(Looper.getMainLooper())
    private val io: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "wolvy-downloads").apply { isDaemon = true }
    }
    private val media = OfflineMedia.get(app)
    private val store = OfflineStore(media.dir)
    private val source = AppRenderVideoSource(app, sdkHeader ?: "wolvy-android/${BuildConfig.SDK_VERSION}")
    private val listeners = CopyOnWriteArrayList<WolvyDownloadListener>()
    /**
     * A download still asking Wolvy and fetching the licence (not in the store yet): one per
     * [download] call, so a call that [remove] cancelled is never taken for a later one.
     */
    private class Preparing(val download: WolvyDownload, val order: Long) {
        /** [pause] was called meanwhile: the download is added stopped. */
        @Volatile var paused = false

        fun snapshot(): WolvyDownload = download.copy(state = if (paused) DownloadState.PAUSED else DownloadState.QUEUED)
    }

    private val preparing = ConcurrentHashMap<String, Preparing>()
    /** Orders [preparing] for [list]; main thread only. */
    private var preparingCount = 0L
    /**
     * Videos whose [remove] has not finished on the downloads thread yet: a [download] meanwhile
     * is a new one (the old record is deleted first, in order).
     */
    private val removing = ConcurrentHashMap<String, Int>()
    /** The token providers: of the videos downloaded in this run, and [tokenProvider]. */
    private val providers = TokenProviders()
    /** Downloads whose CDN token was refreshed after a refusal, so it happens once per failure. */
    private val cdnRefreshed = ConcurrentHashMap.newKeySet<String>()
    private val renewLock = Any()
    @Volatile private var lastMaintenance = 0L

    /** This device's Widevine level: "L1" (hardware), "L2", "L3" (software) or "unknown". */
    public val widevineLevel: String = WidevineLevel.read()
    private val softwareDrm = widevineLevel == "L2" || widevineLevel == "L3"

    /**
     * Gives a fresh viewer token, with `allow_download`, for a renewal when the one kept with the
     * download has expired. Without it, a licence is renewed only while that token is valid or
     * when the video is played with a token that allows downloads.
     */
    public var tokenProvider: ViewerTokenProvider?
        get() = providers.global
        set(value) { providers.global = value }

    /**
     * Forgets every token provider: the ones given with [download] (per video) and
     * [tokenProvider]. Call it when the code that registered the providers goes away (for
     * example when a Flutter engine detaches or a React Native bundle reloads), so a provider
     * that can no longer answer is never asked again. Downloads stay; their renewals use the
     * token kept with each download until providers are given again.
     */
    public fun clearTokenProviders() {
        providers.clear()
    }

    private val manager: DownloadManager get() = media.downloadManager

    private fun now(): Long = System.currentTimeMillis() / 1000

    // ---- start -----------------------------------------------------------------------------

    private fun start() {
        // The random install id of pre-release builds: the device is now its device key.
        background { app.deleteSharedPreferences(PREFS) }
        manager.addListener(managerListener)
        for (r in store.downloads()) {
            if (r.active) cdnHeaders(r)
            // A play still open belongs to a run that ended: it is over.
            if (r.plays.any { it.open }) store.update(r) { rec -> rec.plays.forEach { it.open = false } }
        }
        try {
            (app.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager)
                .registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) = maintain(force = false)
                })
        } catch (e: Exception) {
            Log.i(TAG, "downloads: no network callback (${e.javaClass.simpleName})")
        }
        // Unfinished downloads go on (the service keeps them alive in the background).
        if (serviceDeclared() && manager.currentDownloads.any { !it.isTerminalState }) {
            try { DownloadService.start(app, WolvyDownloadService::class.java) } catch (e: Exception) {
                Log.i(TAG, "downloads: service not started now (${e.javaClass.simpleName})")
            }
        }
        maintain(force = true)
    }

    // ---- the public API --------------------------------------------------------------------

    /**
     * Downloads [video] (or continues it, or renews its licence when it is due). Picks the
     * tallest rendition at or under [maxHeight] (720 by default; 480 at most on a software-DRM
     * phone) and its audio. The licence is asked for first, so a refused download uses no
     * bandwidth.
     *
     * The viewer token must allow downloads (`allow_download`). Progress and the outcome arrive
     * as [WolvyDownloadListener] events.
     *
     * @throws IllegalStateException when [WolvyDownloadService] is not declared in the manifest.
     */
    @JvmOverloads
    public fun download(video: WolvyVideo, maxHeight: Int = OfflineRules.DEFAULT_MAX_HEIGHT) {
        require(maxHeight in 144..4320) { "maxHeight must be between 144 and 4320." }
        check(serviceDeclared()) {
            "Declare net.wolvy.player.WolvyDownloadService in AndroidManifest.xml to download (see WolvyDownloadService)."
        }
        video.tokenProvider?.let { providers.put(video.videoId, it) }
        if (preparing.containsKey(video.videoId)) return
        // While a remove() of the video is under way, its record goes first: this is a new download.
        val existing = store.get(video.videoId)?.takeIf { !removing.containsKey(video.videoId) }
        // Continued only for the same viewer; another viewer's download of this video is replaced.
        if (existing != null && existing.active && existing.accountId == video.accountId &&
            OfflineRules.sameViewer(video.viewerToken, existing.viewerId)) {
            background(video.videoId) { continueDownload(existing, video) }
            return
        }
        if (existing != null) forget(existing)
        val entry = Preparing(WolvyDownload(video.videoId, video.accountId, null, DownloadState.QUEUED, 0f, 0, null, null), ++preparingCount)
        preparing[video.videoId] = entry
        emitState(entry.snapshot())
        background(video.videoId) { prepare(video, maxHeight, entry) }
    }

    /** Pauses one download (one still being prepared too); [resume] continues it. */
    public fun pause(videoId: String) {
        preparing[videoId]?.let { p ->
            if (!p.paused) {
                p.paused = true
                emitState(p.snapshot())
            }
            return
        }
        manager.setStopReason(videoId, STOP_PAUSED)
    }

    /** Continues a paused download, and starts a failed one again. */
    public fun resume(videoId: String) {
        preparing[videoId]?.let { p ->
            if (p.paused) {
                p.paused = false
                emitState(p.snapshot())
            }
            return
        }
        val r = store.get(videoId)
        if (r != null && r.active && !removing.containsKey(videoId)) {
            val d = mediaState(videoId)
            if (d == null || d.state == Download.STATE_FAILED) {
                // Failed (or lost): the same request again, with a fresh CDN token if it needs one.
                background(videoId) { restart(r, null) }
                return
            }
        }
        try {
            DownloadService.sendSetStopReason(app, WolvyDownloadService::class.java, videoId, Download.STOP_REASON_NONE, false)
        } catch (e: IllegalStateException) {
            manager.setStopReason(videoId, Download.STOP_REASON_NONE)
            // The manager starts paused and only the service resumes it: it is not running.
            manager.resumeDownloads()
        }
    }

    /**
     * Deletes the video's files and licence from this phone and tells Wolvy (now, or when next
     * online), which frees the device for the viewer's other downloads. On Android 9 and
     * earlier the licence itself stays in the phone's DRM store, with nothing to play, until it
     * ends. An id with no download sends no event.
     */
    public fun remove(videoId: String) {
        val wasPreparing = preparing.remove(videoId) != null
        providers.remove(videoId)
        removeMedia(videoId)
        removing.merge(videoId, 1, Int::plus)
        background {
            var removed = wasPreparing
            try {
                // After a renewal that is running, never in the middle of it: its new licence is
                // then on the record and removed here. A download being prepared when remove()
                // was called has put its record by now (same thread, in order): removed here too.
                synchronized(renewLock) {
                    val r = store.get(videoId)
                    if (r != null) {
                        r.keySetId?.let { media.removeLicence(it) }
                        media.deleteCaptions(videoId)
                        media.clearCdnHeaders(r.accountId, videoId)
                        store.markDeleted(videoId)
                        removed = true
                    }
                }
            } finally {
                removing.computeIfPresent(videoId) { _, n -> if (n > 1) n - 1 else null }
            }
            if (removed) main.post { listeners.forEach { l -> safe { l.onDownloadRemoved(videoId) } } }
            sync()
        }
    }

    /**
     * [remove] for every download. Call it when the viewer signs out of your app: a download
     * plays only for the viewer it was made for, and this also frees their device on Wolvy.
     */
    public fun removeAll() {
        (store.downloads().map { it.videoId } + preparing.keys).distinct().forEach { remove(it) }
    }

    /** Every download, newest first (the ones still being prepared are the newest). */
    public fun list(): List<WolvyDownload> {
        val pending = preparing.values.sortedByDescending { it.order }.map { it.snapshot() }
        val records = store.downloads().filter { r -> !preparing.containsKey(r.videoId) }
            .sortedByDescending { it.createdAt }.map { snapshot(it) }
        return pending + records
    }

    /** One download, or null. */
    public fun get(videoId: String): WolvyDownload? =
        preparing[videoId]?.snapshot() ?: store.get(videoId)?.let { snapshot(it) }

    /**
     * Sends the plays of downloaded videos to Wolvy, learns of revoked downloads (and deletes
     * them), and renews licences that are due. The SDK does this by itself at start, when the
     * network comes back and after each play; call it when the app comes to the front if you like.
     */
    public fun sync() {
        background { maintainNow() }
    }

    public fun addListener(listener: WolvyDownloadListener) { listeners.addIfAbsent(listener) }
    public fun removeListener(listener: WolvyDownloadListener) { listeners.remove(listener) }

    // ---- a new download --------------------------------------------------------------------

    private class Asked(val video: WolvyVideo, val data: PlaybackData, val grant: PlaybackData.OfflineGrant)

    /**
     * `app_render_video` with a purpose, refreshing the viewer token as streaming does. For an
     * existing download, [viewerId] is its viewer: a refreshed token must be for them.
     */
    private fun ask(video: WolvyVideo, ask: AppRenderVideoSource.OfflineAsk, viewerId: String? = null): Asked {
        // A refreshed token must still allow downloads: a renewal with one that doesn't would
        // make Wolvy revoke the download. Nor may it be another viewer's.
        val provider = providers.pick(video.videoId, video.tokenProvider)?.let { p ->
            ViewerTokenProvider { v ->
                p.fetchViewerToken(v)?.takeIf { TokenClaims.allowsDownload(it) && (viewerId == null || OfflineRules.sameViewer(it, viewerId)) }
            }
        }
        val v = WolvyVideo(video.videoId, video.accountId, video.viewerToken, provider)
        val r = PlaybackFetcher(PlaybackSource { vv, _ -> source.fetchOffline(vv, ask) }).fetch(v, null, now())
        val grant = r.data.offline
            ?: throw WolvyError(WolvyError.Code.FAILED, "Wolvy's answer has no download.", "bad_answer")
        return Asked(r.video, r.data, grant)
    }

    private fun prepare(video: WolvyVideo, maxHeight: Int, entry: Preparing) {
        var granted: Asked? = null
        try {
            val cap = OfflineRules.heightCap(maxHeight, softwareDrm)
            var asked = ask(video, AppRenderVideoSource.OfflineAsk("download", cap, null))
            granted = asked
            val manifestUri = OfflineMedia.manifestUri(asked.data.serverId, video.accountId, video.videoId)
            val net = media.network(asked.data.cdnHeaders)
            val period = DashUtil.loadManifest(net.createDataSource(), Uri.parse(manifestUri)).getPeriod(0)

            // The video rendition, and the audio.
            val candidates = period.adaptationSets.withIndex()
                .filter { it.value.type == C.TRACK_TYPE_VIDEO }
                .flatMap { (g, set) ->
                    set.representations.withIndex().map { (i, rep) -> Triple(g, i, rep) }
                }
            val rules = candidates.mapIndexed { n, (_, _, rep) -> OfflineRules.Rendition(n, rep.format.height, rep.format.bitrate) }
            val pick = OfflineRules.pick(rules, cap)?.let { candidates[it.index] }
                ?: throw if (softwareDrm) hardwareDrmRequired() else WolvyError(WolvyError.Code.PLAYBACK_ERROR,
                    "This video has no quality that can be downloaded on this device.", "download_not_supported")
            val (videoGroup, videoIndex, rep) = pick
            val height = rep.format.height

            // The licence holds one tier's key: when the rendition is in another tier than asked
            // (a video without 720p, say), ask again for its height. Wolvy replaces the first download.
            if (OfflineRules.tier(height) != asked.grant.tier) {
                asked = ask(asked.video, AppRenderVideoSource.OfflineAsk("download", height, null))
                granted = asked
            }
            // Software DRM gets nothing unless the account allows it: stop before the licence request.
            if (softwareDrm && !TokenClaims.allowsSoftwareDrm(asked.data.licenceToken)) throw hardwareDrmRequired()

            val keys = ArrayList<StreamKey>()
            keys.add(StreamKey(0, videoGroup, videoIndex))
            period.adaptationSets.withIndex().firstOrNull { it.value.type == C.TRACK_TYPE_AUDIO && it.value.representations.isNotEmpty() }
                ?.let { (g, set) ->
                    val best = set.representations.withIndex().maxBy { it.value.format.bitrate }
                    keys.add(StreamKey(0, g, best.index))
                }

            val init = rep.format.drmInitData
                ?: DashUtil.loadSampleFormat(net.createDataSource(), C.TRACK_TYPE_VIDEO, rep)?.drmInitData
                ?: throw WolvyError(WolvyError.Code.PLAYBACK_ERROR, "This video has no Widevine data.", "download_not_supported")
            val format = rep.format.buildUpon().setDrmInitData(init).build()

            // The licence first: a refused download uses no bandwidth.
            val keySetId = licence(asked.data, format)

            val t = now()
            val record = OfflineRecord(
                videoId = video.videoId,
                accountId = video.accountId,
                viewerToken = asked.video.viewerToken,
                downloadId = asked.grant.downloadId,
                reportKey = asked.grant.reportKey,
                seconds = asked.grant.seconds,
                licensedAt = t,
                expiresAt = t + asked.grant.seconds,
                tier = asked.grant.tier,
                height = height,
                manifestUri = manifestUri,
                streamKeys = keys.map { intArrayOf(it.periodIndex, it.groupIndex, it.streamIndex) },
                keySetId = keySetId,
                drm = media.schemes(init),
                cdnToken = asked.data.cdnToken,
                cdnExp = asked.data.cdnExpires,
                sessionId = asked.data.sessionId,
                meta = asked.data.meta ?: JSONObject(),
                status = OfflineRecord.STATUS_ACTIVE,
                reason = null,
                plays = ArrayList(),
                captionLanguages = ArrayList(),
                createdAt = t,
            )
            saveCaptions(record, asked.data)
            store.put(record)
            cdnHeaders(record)
            val request = DownloadRequest.Builder(video.videoId, Uri.parse(manifestUri))
                .setMimeType(MimeTypes.APPLICATION_MPD)
                .setStreamKeys(keys)
                .setKeySetId(keySetId)
                .build()
            main.post {
                if (!preparing.remove(video.videoId, entry)) {
                    // remove() was called while it was being prepared: its part on this thread,
                    // which runs after this one, deletes the record. Nothing is downloaded.
                    return@post
                }
                addToService(request, if (entry.paused) STOP_PAUSED else Download.STOP_REASON_NONE)
                // The service adds it a moment later: until then it is queued (or paused).
                emitState(added(record, entry.paused))
            }
        } catch (e: Throwable) {
            if (!Limits.survivable(e)) throw e
            val error = toError(e)
            Log.w(TAG, "download ${video.videoId}: $error")
            // Wolvy counts the download it opened against the viewer's devices: tell it it is gone.
            granted?.let { a ->
                store.put(failedRow(video, a))
                sync()
            }
            main.post {
                if (!preparing.remove(video.videoId, entry)) return@post
                val failed = entry.download.copy(state = DownloadState.FAILED, error = error)
                listeners.forEach { l -> safe { l.onDownloadFailed(failed, error) } }
            }
        }
    }

    private fun hardwareDrmRequired() = WolvyError(WolvyError.Code.DEVICE_NOT_SUPPORTED,
        "Downloads need a device with hardware DRM.", "hardware_drm_required")

    /** A deleted record for a download Wolvy opened but the phone never used: its report frees the device. */
    private fun failedRow(video: WolvyVideo, a: Asked) = OfflineRecord(
        video.videoId, video.accountId, a.video.viewerToken, a.grant.downloadId, a.grant.reportKey, 0, 0, 0,
        a.grant.tier, 0, "", emptyList(), null, emptyList(), null, null, null, JSONObject(),
        OfflineRecord.STATUS_DELETED, "failed", ArrayList(), ArrayList(), now(),
    )

    private fun licence(data: PlaybackData, format: Format): ByteArray = try {
        media.downloadLicence(data.licenceUrl, data.licenceHeaders, data.licenceSigner, format)
    } catch (e: Exception) {
        val http = generateSequence(e as Throwable) { it.cause }.filterIsInstance<HttpDataSource.InvalidResponseCodeException>().firstOrNull()
        val offline = http == null && generateSequence(e as Throwable) { it.cause }.any { it is IOException }
        throw licenceError(offline, http?.responseCode, Scrub.summary(e))
    }

    private fun saveCaptions(record: OfflineRecord, data: PlaybackData) {
        val video = WolvyVideo(record.videoId, record.accountId, record.viewerToken)
        for (c in data.captions) {
            try {
                val file = media.captionFile(record.videoId, c.language)
                file.parentFile?.mkdirs()
                file.writeText(httpGet(data.captionUrl(video, c.language)))
                record.captionLanguages.add(c.language)
            } catch (e: Exception) {
                Log.i(TAG, "download ${record.videoId}: captions ${c.language} not saved (${e.javaClass.simpleName})")
            }
        }
    }

    // ---- an existing download --------------------------------------------------------------

    private fun continueDownload(r: OfflineRecord, video: WolvyVideo) {
        val d = mediaState(r.videoId)
        when (d?.state) {
            Download.STATE_COMPLETED -> when (renew(r.videoId, video.viewerToken)) {
                // A renewal sends its own event, and a revocation its failure.
                Renewal.RENEWED, Renewal.REVOKED -> Unit
                // Not due, or not renewed now: the download as it is, so the app is not left waiting.
                else -> emitState(r)
            }
            Download.STATE_STOPPED -> main.post { resume(r.videoId) }
            Download.STATE_QUEUED, Download.STATE_DOWNLOADING, Download.STATE_RESTARTING -> emitState(r)
            else -> restart(r, video.viewerToken)
        }
    }

    /** A failed or lost download: a fresh CDN token when it is near its end, then the same request again. */
    private fun restart(r: OfflineRecord, hint: String?) {
        val exp = r.cdnExp
        if (exp == null || exp - now() < 600) {
            val token = pickToken(r, hint)
            if (token == null) {
                emitFailed(r, WolvyError(WolvyError.Code.PLAYBACK_ERROR, "A viewer token that allows downloads is needed.", "viewer_token_required"))
                return
            }
            try {
                val a = ask(WolvyVideo(r.videoId, r.accountId, token), AppRenderVideoSource.OfflineAsk("download", null, r.downloadId), r.viewerId)
                store.update(r) {
                    it.cdnToken = a.data.cdnToken
                    it.cdnExp = a.data.cdnExpires
                    it.sessionId = a.data.sessionId
                    it.viewerToken = a.video.viewerToken
                }
                cdnHeaders(r)
            } catch (e: Exception) {
                val error = toError(e)
                if (error.reason in GONE) revokeLocal(r, error) else emitFailed(r, error)
                return
            }
        }
        val request = DownloadRequest.Builder(r.videoId, Uri.parse(r.manifestUri))
            .setMimeType(MimeTypes.APPLICATION_MPD)
            .setStreamKeys(r.streamKeys.map { StreamKey(it[0], it[1], it[2]) })
            .apply { r.keySetId?.let { setKeySetId(it) } }
            .build()
        main.post { addToService(request) }
    }

    // ---- renewal -----------------------------------------------------------------------------

    /** How a renewal went. [NETWORK]: Wolvy could not be reached (or was busy); [FAILED]: refused. */
    internal enum class Renewal { RENEWED, NOT_DUE, NO_TOKEN, REVOKED, NETWORK, FAILED }

    internal enum class Ended { PLAY, STREAM, EXPIRED }

    /** Server codes that mean the download is gone for good. */
    private val GONE = setOf("download_revoked", "download_not_found", "video_not_found")

    /**
     * Renews the licence of [videoId] if more than half of it is used (or [force]): a fresh
     * licence with no new download. [hint] is a viewer token to try
     * first (the one the video is being played with); it is used only if it allows downloads.
     */
    internal fun renew(videoId: String, hint: String?, force: Boolean = false): Renewal {
        synchronized(renewLock) { return renewLocked(videoId, hint, force) }
    }

    private fun renewLocked(videoId: String, hint: String?, force: Boolean): Renewal {
        val r = store.get(videoId) ?: return Renewal.NOT_DUE
        if (!r.active) return Renewal.REVOKED
        if (!force && !OfflineRules.renewDue(r.licensedAt, r.seconds, now())) return Renewal.NOT_DUE
        val token = pickToken(r, hint) ?: return Renewal.NO_TOKEN
        val init = media.drmInitData(r.drm) ?: return Renewal.FAILED
        try {
            val a = ask(WolvyVideo(r.videoId, r.accountId, token), AppRenderVideoSource.OfflineAsk("renew", null, r.downloadId), r.viewerId)
            val keySetId = licence(a.data, Format.Builder().setDrmInitData(init).build())
            var old: ByteArray? = null
            val t = now()
            val kept = store.updateIfActive(r) {
                old = it.keySetId
                it.keySetId = keySetId
                it.licensedAt = t
                it.seconds = a.grant.seconds
                it.expiresAt = t + a.grant.seconds
                it.viewerToken = a.video.viewerToken
            }
            if (!kept) {
                // Removed or revoked while the licence was fetched: the new licence must not stay
                // on the phone, nor be played.
                media.removeLicence(keySetId)
                Log.i(TAG, "download $videoId: removed during its renewal")
                return Renewal.REVOKED
            }
            old?.let { media.removeLicence(it) }
            Log.i(TAG, "download $videoId: licence renewed for ${a.grant.seconds} s")
            emitState(r)
            return Renewal.RENEWED
        } catch (e: WolvyError) {
            if (e.reason in GONE) {
                revokeLocal(r, e)
                return Renewal.REVOKED
            }
            Log.i(TAG, "download $videoId: not renewed now (${e.reason})")
            return if (e.code == WolvyError.Code.NETWORK_ERROR) Renewal.NETWORK else Renewal.FAILED
        } catch (e: Exception) {
            Log.i(TAG, "download $videoId: not renewed now (${e.javaClass.simpleName})")
            return if (e is IOException) Renewal.NETWORK else Renewal.FAILED
        }
    }

    /**
     * A viewer token that allows downloads and lasts at least a minute: [hint], the kept one, or
     * the provider's. A token for another viewer is never used (Wolvy would not find the download).
     */
    private fun pickToken(r: OfflineRecord, hint: String?): String? {
        fun usable(t: String?) = t != null && t.isNotBlank() && TokenClaims.allowsDownload(t) &&
            (TokenClaims.expiresAt(t)?.let { it - now() > 60 } ?: true)
        if (usable(hint) && OfflineRules.sameViewer(hint!!, r.viewerId)) return hint
        if (usable(r.viewerToken)) return r.viewerToken
        val provider = providers.pick(r.videoId) ?: return null
        return try {
            provider.fetchViewerToken(WolvyVideo(r.videoId, r.accountId, r.viewerToken.ifBlank { "-" }))
                ?.trim()?.takeIf { TokenClaims.allowsDownload(it) && OfflineRules.sameViewer(it, r.viewerId) }
        } catch (e: Exception) {
            Log.i(TAG, "download ${r.videoId}: the token provider failed (${e.javaClass.simpleName})")
            null
        }
    }

    /** Wolvy says the download is gone: delete the files and licence, keep the entry as revoked. */
    private fun revokeLocal(r: OfflineRecord, error: WolvyError) {
        Log.i(TAG, "download ${r.videoId}: revoked (${error.reason})")
        // After a renewal that is running (its new licence is then the one removed here).
        synchronized(renewLock) {
            val keys = r.keySetId
            store.update(r) {
                it.status = OfflineRecord.STATUS_REVOKED
                it.reason = error.reason
                it.keySetId = null
            }
            keys?.let { media.removeLicence(it) }
        }
        media.deleteCaptions(r.videoId)
        media.clearCdnHeaders(r.accountId, r.videoId)
        removeMedia(r.videoId)
        emitFailed(r, error)
    }

    // ---- the report: plays and deletions ---------------------------------------------------

    private fun maintain(force: Boolean) {
        val t = SystemClock.elapsedRealtime()
        if (!force && t - lastMaintenance < MAINTENANCE_GAP_MS) return
        lastMaintenance = t
        background { maintainNow() }
    }

    private fun maintainNow() {
        if (!online()) return
        report()
        for (r in store.downloads()) {
            if (r.active && mediaState(r.videoId)?.state == Download.STATE_COMPLETED) renew(r.videoId, null)
        }
    }

    /**
     * Sends ended plays and deletions to Wolvy, signed per download with its report key. A play
     * is stored once even if sent twice; a deletion frees the viewer's device.
     * Every active download is in it, with or without plays: the answer gives each one's state, so
     * a revocation reaches the phone the next time it is online, not only at the next renewal.
     * Each account is sent on its own (one that fails waits; the others go on), plays with their
     * start on Wolvy's clock, in requests Wolvy takes ([OfflineReport]).
     */
    private fun report() {
        OfflineReport.send(
            OfflineReport.due(store.all()),
            clockOffset = { account -> source.clockOffset(account) },
            // Signed with the device key, over these exact bytes.
            post = { account, body -> source.sync(account, body) },
            settle = ::settle,
            log = { Log.i(TAG, it) },
        )
    }

    private fun settle(r: OfflineRecord, plays: List<OfflinePlay>, result: JSONObject?) {
        val outcome = result?.optString("result") ?: return
        val deleted = r.status == OfflineRecord.STATUS_DELETED
        val ids = plays.map { it.id }.toSet()
        // ok: stored. bad_signature or invalid: they never will be. Either way they go.
        store.update(r) { rec -> rec.plays.removeAll { it.id in ids || (!it.open && it.seconds <= 0) } }
        when {
            deleted && outcome in setOf("ok", "not_found", "bad_signature", "invalid") -> store.drop(r)
            outcome == "not_found" ->
                revokeLocal(r, WolvyError(WolvyError.Code.PLAYBACK_ERROR, "This download is not on Wolvy any more.", "download_not_found"))
            outcome == "ok" && r.active && result.optString("state") in setOf("revoked", "deleted", "replaced") ->
                revokeLocal(r, WolvyError(WolvyError.Code.PLAYBACK_ERROR, "This download was removed.", "download_revoked"))
        }
    }

    // ---- for WolvyPlayer: offline plays ------------------------------------------------------

    /** What [WolvyPlayer] plays instead of streaming. */
    internal class LocalCopy(
        val videoId: String,
        val manifestUri: String,
        val streamKeys: List<StreamKey>,
        val keySetId: ByteArray,
        val data: PlaybackData,
        val captionLanguages: List<String>,
    )

    internal sealed class Local {
        class Play(val copy: LocalCopy) : Local()
        class Failed(val error: WolvyError) : Local()
        /** The copy's licence ended and Wolvy would not renew it: stream with [video]'s token. */
        object Stream : Local()
    }

    /**
     * The local copy of [video], or null to stream. Called on the player's background thread.
     * An ended licence is renewed first when the phone is online; one past half its life is
     * renewed in the background. [video]'s token is used for that only if it allows downloads.
     * When Wolvy would not renew an ended licence, the video streams ([Local.Stream]); offline,
     * it waits for the network (`download_expired`).
     */
    internal fun openLocal(video: WolvyVideo, assumeEnded: Boolean = false): Local? {
        val r = store.get(video.videoId) ?: return null
        if (r.accountId != video.accountId || !r.active) return null
        // Only for the viewer it was downloaded for: anyone else on this phone streams (and gets
        // what their own token allows).
        if (!OfflineRules.sameViewer(video.viewerToken, r.viewerId)) {
            Log.i(TAG, "download ${r.videoId}: another viewer's token; streaming")
            return null
        }
        if (mediaState(r.videoId)?.state != Download.STATE_COMPLETED) return null
        var keySetId = r.keySetId ?: return null
        // The phone's DRM module counts the licence's time; when it can't say, the clock does.
        val left = media.secondsLeft(keySetId)
        val ended = assumeEnded || (if (left != null) left <= 0 else now() >= r.expiresAt)
        if (ended) {
            // The phone's DRM module says it has ended, whatever the phone's clock says.
            if (r.expiresAt > now()) store.update(r) { it.expiresAt = now() }
            emitState(r)
            val isOnline = online()
            val renewal = if (isOnline) renew(r.videoId, video.viewerToken, force = true) else null
            when (whenEnded(isOnline, renewal)) {
                Ended.PLAY -> keySetId = r.keySetId ?: return Local.Failed(expiredError())
                Ended.STREAM -> {
                    Log.i(TAG, "download ${r.videoId}: not renewed ($renewal); streaming")
                    return Local.Stream
                }
                Ended.EXPIRED -> return Local.Failed(expiredError())
            }
        } else if (OfflineRules.renewDue(r.licensedAt, r.seconds, now())) {
            background { if (online()) renew(r.videoId, video.viewerToken) }
        }
        return Local.Play(LocalCopy(
            r.videoId, r.manifestUri, r.streamKeys.map { StreamKey(it[0], it[1], it[2]) }, keySetId,
            PlaybackData.local(r.meta), r.captionLanguages.toList(),
        ))
    }

    /** After a licence error while playing the local copy: renewed (play again) or the error to show. */
    internal fun afterLocalLicenceError(video: WolvyVideo): Local {
        val r = store.get(video.videoId) ?: return Local.Failed(expiredError())
        val keys = r.keySetId
        val left = keys?.let { media.secondsLeft(it) }
        if (left != null && left > 0) {
            return Local.Failed(WolvyError(WolvyError.Code.PLAYBACK_ERROR, "The download's licence was refused.", "licence_refused"))
        }
        return openLocal(video, assumeEnded = true) ?: Local.Failed(expiredError())
    }

    private fun expiredError() = WolvyError(WolvyError.Code.PLAYBACK_ERROR,
        "This download has expired. Connect to the internet to renew it.", "download_expired")

    internal fun captionFile(videoId: String, language: String): File = media.captionFile(videoId, language)

    internal val readOnlyMedia get() = media.readOnly()

    /** A play of a downloaded video starts: returns its id. */
    internal fun playStarted(videoId: String): String {
        val id = UUID.randomUUID().toString()
        val t = now()
        background {
            store.get(videoId)?.let { r ->
                store.update(r) {
                    it.plays.add(OfflinePlay(id, t, 0, 0, open = true))
                    while (it.plays.size > MAX_KEPT_PLAYS) it.plays.removeAt(0)
                }
            }
        }
        return id
    }

    /** How far the play got; [ended] closes it, and it is reported when the phone is online. */
    internal fun playProgress(videoId: String, playId: String, seconds: Int, position: Int, ended: Boolean) {
        background {
            val r = store.get(videoId) ?: return@background
            store.update(r) { rec ->
                rec.plays.firstOrNull { it.id == playId }?.let { p ->
                    p.seconds = maxOf(p.seconds, seconds)
                    p.position = position
                    if (ended) p.open = false
                }
            }
            if (ended) maintain(force = true)
        }
    }

    // ---- download events -------------------------------------------------------------------

    private val managerListener = object : DownloadManager.Listener {
        override fun onDownloadChanged(downloadManager: DownloadManager, download: Download, finalException: Exception?) {
            val id = download.request.id
            // Removing: remove() or a revocation reports it.
            if (download.state == Download.STATE_REMOVING) return
            val r = store.get(id) ?: return
            if (download.state == Download.STATE_FAILED) {
                val http = finalException?.let { e ->
                    generateSequence(e as Throwable) { it.cause }.filterIsInstance<HttpDataSource.InvalidResponseCodeException>().firstOrNull()
                }
                // The CDN token ended (a download paused for more than a day): once, a fresh one.
                if (http != null && http.responseCode in setOf(401, 403, 410) && cdnRefreshed.add(id)) {
                    store.update(r) { it.cdnExp = 0 }
                    background(id) { restart(r, null) }
                    return
                }
                val full = finalException != null && generateSequence(finalException as Throwable) { it.cause }
                    .any { (it.message ?: "").contains("ENOSPC") || (it.message ?: "").contains("No space left") }
                emitFailed(r, WolvyError(WolvyError.Code.NETWORK_ERROR,
                    if (full) "The phone is out of storage." else "The download stopped.",
                    if (full) "storage_full" else "network",
                    finalException?.let { ScrubbedCause(Scrub.summary(it)) }))
                return
            }
            if (download.state == Download.STATE_COMPLETED) cdnRefreshed.remove(id)
            emitState(snapshot(r, download))
            pollProgress()
        }
    }

    private val progressTick = object : Runnable {
        override fun run() {
            val running = manager.currentDownloads.filter { it.state == Download.STATE_DOWNLOADING }
            for (d in running) {
                val r = store.get(d.request.id) ?: continue
                val s = snapshot(r, d)
                listeners.forEach { l -> safe { l.onDownloadProgress(s) } }
            }
            if (running.isNotEmpty()) main.postDelayed(this, 1000)
        }
    }

    private fun pollProgress() {
        main.removeCallbacks(progressTick)
        main.postDelayed(progressTick, 1000)
    }

    // ---- helpers -----------------------------------------------------------------------------

    /**
     * The download's state. On the main thread, the manager's live list first; elsewhere only the
     * index (a database the manager writes at every change), as the manager itself is not
     * thread-safe.
     */
    private fun mediaState(videoId: String): Download? {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            manager.currentDownloads.firstOrNull { it.request.id == videoId }?.let { return it }
        }
        return try { manager.downloadIndex.getDownload(videoId) } catch (e: IOException) { null }
    }

    /**
     * Hands a request to [WolvyDownloadService]. Android refuses to start a service from the
     * background; the download then runs in the app's process while it is alive.
     */
    private fun addToService(request: DownloadRequest, stopReason: Int = Download.STOP_REASON_NONE) {
        try {
            DownloadService.sendAddDownload(app, WolvyDownloadService::class.java, request, stopReason, false)
        } catch (e: IllegalStateException) {
            Log.i(TAG, "downloads: service not started from the background; downloading in the app")
            manager.addDownload(request, stopReason)
            // The manager starts paused and only the service resumes it: it is not running.
            manager.resumeDownloads()
        }
    }

    /** A download just handed to the service: queued, or paused when [paused]. */
    private fun added(r: OfflineRecord, paused: Boolean) = WolvyDownload(
        r.videoId, r.accountId, r.meta.optString("title").ifEmpty { null },
        if (paused) DownloadState.PAUSED else DownloadState.QUEUED, 0f, 0L,
        r.height.takeIf { it > 0 }, r.expiresAt.takeIf { it > 0 },
    )

    private fun snapshot(r: OfflineRecord, known: Download? = null): WolvyDownload {
        val d = known ?: mediaState(r.videoId)
        val state = when {
            r.status == OfflineRecord.STATUS_REVOKED -> DownloadState.REVOKED
            d == null -> DownloadState.FAILED
            d.state == Download.STATE_COMPLETED -> if (now() >= r.expiresAt) DownloadState.EXPIRED else DownloadState.DOWNLOADED
            d.state == Download.STATE_DOWNLOADING -> DownloadState.DOWNLOADING
            d.state == Download.STATE_STOPPED -> DownloadState.PAUSED
            d.state == Download.STATE_FAILED || d.state == Download.STATE_REMOVING -> DownloadState.FAILED
            else -> DownloadState.QUEUED
        }
        val percent = when {
            d == null -> 0f
            d.state == Download.STATE_COMPLETED -> 100f
            else -> d.percentDownloaded.takeIf { it >= 0 } ?: 0f
        }
        return WolvyDownload(
            r.videoId, r.accountId, r.meta.optString("title").ifEmpty { null }, state, percent,
            d?.bytesDownloaded ?: 0L, r.height.takeIf { it > 0 }, r.expiresAt.takeIf { it > 0 },
            r.reason?.let { WolvyError(WolvyError.Code.PLAYBACK_ERROR, "Download $state.", it) },
        )
    }

    private fun cdnHeaders(r: OfflineRecord) {
        media.setCdnHeaders(r.accountId, r.videoId, buildMap {
            r.cdnToken?.let { put("X-CDN-Token", it) }
            r.cdnExp?.let { put("X-CDN-Exp", it.toString()) }
            r.sessionId?.let { put("X-CDN-Session", it) }
        })
    }

    /** A download that is not active any more (revoked, or failed earlier) before a new one. */
    private fun forget(r: OfflineRecord) {
        removeMedia(r.videoId)
        background {
            synchronized(renewLock) {
                r.keySetId?.let { media.removeLicence(it) }
                store.markDeleted(r.videoId)
            }
        }
    }

    private fun removeMedia(videoId: String) {
        val run = Runnable {
            try {
                if (serviceDeclared()) DownloadService.sendRemoveDownload(app, WolvyDownloadService::class.java, videoId, false)
                else manager.removeDownload(videoId)
            } catch (e: IllegalStateException) {
                manager.removeDownload(videoId)
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) run.run() else main.post(run)
    }

    private fun emitState(d: WolvyDownload) {
        main.post { listeners.forEach { l -> safe { l.onDownloadState(d) } } }
    }

    /** The record's state, worked out on the main thread, where the download manager lives. */
    private fun emitState(r: OfflineRecord) {
        main.post {
            val s = snapshot(r)
            listeners.forEach { l -> safe { l.onDownloadState(s) } }
        }
    }

    private fun emitFailed(r: OfflineRecord, error: WolvyError) {
        main.post {
            val s = snapshot(r).let { if (it.state == DownloadState.REVOKED) it.copy(error = error) else it.copy(state = DownloadState.FAILED, error = error) }
            listeners.forEach { l -> safe { l.onDownloadFailed(s, error) } }
        }
    }

    /**
     * Runs [block] on the downloads thread. Nothing it throws reaches the app's process (an
     * exception, or a stack overflow or out-of-memory error from a hostile answer): it is logged
     * and, for one download ([videoId]), reported as that download's failure.
     */
    private fun background(videoId: String? = null, block: () -> Unit) {
        io.execute {
            try {
                block()
            } catch (e: Throwable) {
                if (!Limits.survivable(e)) throw e
                val error = toError(e)
                Log.w(TAG, "downloads: ${videoId ?: "background work"} failed: $error")
                if (videoId != null) reportFailure(videoId, error)
            }
        }
    }

    private fun reportFailure(videoId: String, error: WolvyError) {
        val r = try { store.get(videoId) } catch (e: Exception) { null }
        if (r != null) {
            emitFailed(r, error)
            return
        }
        main.post {
            val was = preparing.remove(videoId) ?: return@post
            val failed = was.download.copy(state = DownloadState.FAILED, error = error)
            listeners.forEach { l -> safe { l.onDownloadFailed(failed, error) } }
        }
    }

    private fun toError(e: Throwable): WolvyError = when (e) {
        is WolvyError -> e
        is IOException -> WolvyError(WolvyError.Code.NETWORK_ERROR, "The download could not be prepared.", "network", ScrubbedCause(Scrub.summary(e)))
        else -> WolvyError(WolvyError.Code.FAILED, "The download could not be prepared.", "failed", ScrubbedCause(Scrub.summary(e)))
    }

    @Suppress("DEPRECATION")
    private fun serviceDeclared(): Boolean = try {
        app.packageManager.getServiceInfo(ComponentName(app, WolvyDownloadService::class.java), 0)
        true
    } catch (e: PackageManager.NameNotFoundException) {
        false
    }

    private fun online(): Boolean = try {
        val cm = app.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        cm.getNetworkCapabilities(cm.activeNetwork)?.let {
            it.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) && it.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        } ?: false
    } catch (e: Exception) {
        false
    }

    private inline fun safe(call: () -> Unit) {
        try { call() } catch (e: Exception) { Log.e(TAG, "a WolvyDownloadListener threw", e) }
    }

    private fun httpGet(url: String): String {
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.connectTimeout = 15_000
            c.readTimeout = 20_000
            c.setRequestProperty("User-Agent", media.userAgent)
            if (c.responseCode !in 200..299) throw IOException("HTTP ${c.responseCode}")
            return c.inputStream.use { Limits.readText(it, Limits.CAPTION_BYTES) }
        } finally {
            c.disconnect()
        }
    }
}
