package net.wolvy.player

/**
 * One downloaded (or downloading) video, as [WolvyDownloads.list] and the download events give
 * it. Times are Unix seconds.
 */
public data class WolvyDownload(
    val videoId: String,
    val accountId: Long,
    /** The video's title, when Wolvy gave one. */
    val title: String?,
    val state: DownloadState,
    /** 0 to 100. */
    val percent: Float,
    /** Bytes on the phone so far. */
    val bytes: Long,
    /** The height of the downloaded rendition, once chosen. */
    val height: Int?,
    /**
     * When the licence ends unless it is renewed: the SDK renews it by itself while the phone is
     * online. Null before the licence is fetched.
     */
    val expiresAt: Long?,
    /** For [DownloadState.FAILED] and [DownloadState.REVOKED]: why. */
    val error: WolvyError? = null,
)

/** Where a download stands. [value] is the name the other Wolvy SDKs use. */
public enum class DownloadState(public val value: String) {
    /** Waiting: for Wolvy's answer and the licence, for the network, or for another download. */
    QUEUED("queued"),
    DOWNLOADING("downloading"),
    /** Paused by [WolvyDownloads.pause]. */
    PAUSED("paused"),
    /** On the phone: plays with or without a connection until [WolvyDownload.expiresAt]. */
    DOWNLOADED("downloaded"),
    /** The licence ended while the phone was offline. Online, the SDK renews it (or finds it revoked). */
    EXPIRED("expired"),
    /**
     * The account removed it, or the viewer may no longer download it: the files and licence are
     * deleted (the licence on Android 10 and later). Call [WolvyDownloads.remove] to take it off
     * the list.
     */
    REVOKED("revoked"),
    /** It stopped; [WolvyDownload.error] says why. [WolvyDownloads.download] again tries again. */
    FAILED("failed"),
}

/**
 * Download events, on the main thread. Override only what you need.
 *
 * Failure reasons ([WolvyError.reason]): from Wolvy, `offline_not_allowed` (offline is off for
 * the account, or its plan is not Multi-DRM), `download_not_allowed` (the viewer token has no
 * `allow_download`), `device_limit` (the viewer has downloads on too many other devices),
 * `attestation_required` (only proven apps can download: set up app protection),
 * `viewer_token_required` (no token that allows downloads for a renewal or a restart),
 * `download_not_supported`, `download_revoked`, `download_not_found`, `video_not_found`; from the
 * phone, `hardware_drm_required` (software DRM, and the account doesn't allow it), `licence_refused`,
 * `storage_full`, `network`.
 */
public interface WolvyDownloadListener {
    /** About once a second while a download runs. */
    public fun onDownloadProgress(download: WolvyDownload) {}

    /** The state changed (or the licence was renewed: [WolvyDownload.expiresAt] moved). */
    public fun onDownloadState(download: WolvyDownload) {}

    /** It failed or was revoked; [download] has the new state. */
    public fun onDownloadFailed(download: WolvyDownload, error: WolvyError) {}

    /** [WolvyDownloads.remove] finished: the files are gone, and the licence on Android 10 and later. */
    public fun onDownloadRemoved(videoId: String) {}
}
