package net.wolvy.player.sample

import android.Manifest
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import net.wolvy.player.Progress
import net.wolvy.player.WolvyDownload
import net.wolvy.player.WolvyDownloadListener
import net.wolvy.player.WolvyDownloads
import net.wolvy.player.Qualities
import net.wolvy.player.State
import net.wolvy.player.WolvyError
import net.wolvy.player.WolvyPlayer
import net.wolvy.player.WolvyPlayerListener
import net.wolvy.player.WolvyPlayerView
import net.wolvy.player.WolvyVideo
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The Wolvy Android SDK's sample: paste the `embed_url` that your server gets from
 * POST /v1/videos/{id}/playback-tokens and press Play. In a real app the three values come from
 * your own server; the viewer token is never made in the app.
 *
 * Offline downloads: make the token with `allow_download: true`, press Download, then Play plays
 * the local copy (in airplane mode too). Stream plays from the network even when downloaded.
 */
class MainActivity : AppCompatActivity() {
    private lateinit var player: WolvyPlayer
    private lateinit var playerView: WolvyPlayerView
    private lateinit var form: LinearLayout
    private lateinit var log: TextView
    private lateinit var logScroll: ScrollView
    private lateinit var downloads: WolvyDownloads
    private val clock = SimpleDateFormat("HH:mm:ss", Locale.US)
    private val prefs by lazy { getSharedPreferences("sample", MODE_PRIVATE) }
    private var lastPercent = -10f

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        player = WolvyPlayer(this)

        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        form = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val input = EditText(this).apply {
            hint = "embed_url from your server (https://embed.wolvy.stream/…?vt=…)"
            isSingleLine = true
            setText(prefs.getString("embed", ""))
        }
        fun video(): WolvyVideo? = try {
            WolvyVideo.fromEmbedUrl(input.text.toString()).also { prefs.edit().putString("embed", input.text.toString().trim()).apply() }
        } catch (e: IllegalArgumentException) {
            line("not an embed URL with a viewer token: ${e.message}")
            null
        }
        val buttons = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        fun button(label: String, onClick: () -> Unit) = Button(this).apply {
            text = label
            isAllCaps = false
            setOnClickListener { onClick() }
        }.also { buttons.addView(it) }
        button("Play") { video()?.let { player.load(it); line("load ${it.videoId} (the download, if there is one)") } }
        button("Stream") { video()?.let { player.load(it, preferDownload = false); line("load ${it.videoId} (stream)") } }
        button("Download") {
            video()?.let {
                askForNotifications()
                downloads.download(it)
                line("download ${it.videoId}")
            }
        }
        button("Remove") { video()?.let { downloads.remove(it.videoId); line("remove ${it.videoId}") } }
        button("List") {
            val all = downloads.list()
            if (all.isEmpty()) line("no downloads")
            all.forEach { line(describe(it)) }
        }
        button("Sync") { downloads.sync(); line("sync") }
        form.addView(input)
        form.addView(HorizontalScrollView(this).apply { addView(buttons) })
        root.addView(form)

        playerView = WolvyPlayerView(this)
        playerView.player = player
        root.addView(playerView, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))

        log = TextView(this).apply { textSize = 11f; setPadding(16, 8, 16, 8); setTextIsSelectable(true) }
        logScroll = ScrollView(this).apply { addView(log) }
        root.addView(logScroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 0.6f))
        setContentView(root)

        line("Widevine ${player.widevineLevel}, app id $packageName (must be on the account's Allowed apps)")
        downloads = WolvyDownloads.get(this)
        downloads.addListener(object : WolvyDownloadListener {
            override fun onDownloadState(download: WolvyDownload) = line(describe(download))
            override fun onDownloadProgress(download: WolvyDownload) {
                if (download.percent - lastPercent >= 10f || download.percent < lastPercent) {
                    lastPercent = download.percent
                    line("download ${download.videoId}: ${"%.0f".format(download.percent)} %, ${download.bytes / 1_000_000} MB")
                }
            }
            override fun onDownloadFailed(download: WolvyDownload, error: WolvyError) =
                line("download ${download.videoId} ${download.state.value}: ${error.reason} (${error.message})")
            override fun onDownloadRemoved(videoId: String) = line("download $videoId removed")
        })
        player.addListener(object : WolvyPlayerListener {
            override fun onReady(state: State) =
                line("ready, ${"%.0f".format(state.duration)} s, ${if (state.attested) "app proven (app protection)" else "app not proven"}")
            override fun onPlay(currentTime: Double) = line("play at ${"%.1f".format(currentTime)}")
            override fun onPause(currentTime: Double) = line("pause at ${"%.1f".format(currentTime)}")
            override fun onEnded() = line("ended")
            override fun onSeeked(currentTime: Double) = line("seeked to ${"%.1f".format(currentTime)}")
            override fun onProgress(progress: Progress) = line("progress ${progress.percent} % (${progress.seconds} s)")
            override fun onQualityChange(qualities: Qualities) =
                line("quality ${qualities.available}, picked ${qualities.selected ?: "auto"}, playing ${qualities.playing}")
            override fun onCaptionsChange(active: String?) = line("captions ${active ?: "off"}")
            override fun onRateChange(playbackRate: Float) = line("speed $playbackRate")
            override fun onError(error: WolvyError) = line("error ${error.code.value} (${error.reason}): ${error.message}")
            override fun onFullscreenChange(fullscreen: Boolean) = setFullscreen(fullscreen)
        })
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (form.visibility == View.GONE) setFullscreen(false) else finish()
            }
        })
    }

    private fun describe(d: WolvyDownload): String {
        val ends = d.expiresAt?.let { " until ${SimpleDateFormat("d MMM HH:mm", Locale.US).format(Date(it * 1000))}" } ?: ""
        return "download ${d.videoId}: ${d.state.value}, ${"%.0f".format(d.percent)} %" +
            (d.height?.let { ", ${it}p" } ?: "") + ends + (d.error?.let { " (${it.reason})" } ?: "")
    }

    /** Android 13 and later show the download notification only with this permission. */
    private fun askForNotifications() {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }
    }

    /** The app owns the layout: the view only reports the button. */
    @Suppress("DEPRECATION")
    private fun setFullscreen(on: Boolean) {
        form.visibility = if (on) View.GONE else View.VISIBLE
        logScroll.visibility = if (on) View.GONE else View.VISIBLE
        requestedOrientation = if (on) ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE else ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        window.decorView.systemUiVisibility = if (on) {
            View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
        } else 0
    }

    private fun line(text: String) {
        log.append("${clock.format(Date())}  $text\n")
        logScroll.post { logScroll.fullScroll(View.FOCUS_DOWN) }
    }

    override fun onStop() {
        super.onStop()
        try { player.pause() } catch (_: WolvyError) {}
    }

    override fun onDestroy() {
        playerView.player = null
        player.release()
        super.onDestroy()
    }
}
