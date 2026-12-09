package net.wolvy.player

import android.app.Notification
import android.app.PendingIntent
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.offline.Download
import androidx.media3.exoplayer.offline.DownloadManager
import androidx.media3.exoplayer.offline.DownloadNotificationHelper
import androidx.media3.exoplayer.offline.DownloadService
import androidx.media3.exoplayer.scheduler.Scheduler
import net.wolvy.player.internal.OfflineMedia

/**
 * Keeps downloads going while the app is in the background, with a progress notification.
 * Declare it in your app's AndroidManifest.xml to use [WolvyDownloads] (apps that only stream
 * need nothing):
 *
 * ```
 * <uses-permission android:name="android.permission.FOREGROUND_SERVICE" />
 * <uses-permission android:name="android.permission.FOREGROUND_SERVICE_DATA_SYNC" />
 * <uses-permission android:name="android.permission.POST_NOTIFICATIONS" />
 * <application …>
 *     <service
 *         android:name="net.wolvy.player.WolvyDownloadService"
 *         android:exported="false"
 *         android:foregroundServiceType="dataSync" />
 * </application>
 * ```
 *
 * On Android 13 and later, ask for POST_NOTIFICATIONS to show the notification. The channel's
 * name is the string resource `wolvy_downloads_channel` ("Downloads"); override it to translate.
 */
@OptIn(UnstableApi::class)
public class WolvyDownloadService : DownloadService(
    NOTIFICATION_ID,
    DEFAULT_FOREGROUND_NOTIFICATION_UPDATE_INTERVAL,
    CHANNEL_ID,
    R.string.wolvy_downloads_channel,
    0,
) {
    private companion object {
        const val NOTIFICATION_ID = 0x57_4F_4C
        const val CHANNEL_ID = "wolvy_downloads"
    }

    private val notifications by lazy { DownloadNotificationHelper(this, CHANNEL_ID) }

    /**
     * The downloads first: when Android starts this service again after the app's process ended
     * (a download was running), nothing else has opened them, and without them the downloads
     * would go on without their CDN headers or the CDN token's refresh.
     */
    override fun getDownloadManager(): DownloadManager {
        WolvyDownloads.get(this)
        return OfflineMedia.get(this).downloadManager
    }

    /** No scheduler: unfinished downloads go on when the app next opens [WolvyDownloads]. */
    override fun getScheduler(): Scheduler? = null

    override fun getForegroundNotification(downloads: MutableList<Download>, notMetRequirements: Int): Notification {
        val open = packageManager.getLaunchIntentForPackage(packageName)?.let {
            PendingIntent.getActivity(this, 0, it, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        }
        return notifications.buildProgressNotification(
            this, android.R.drawable.stat_sys_download, open, null, downloads, notMetRequirements,
        )
    }
}
