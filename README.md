# Wolvy Android SDK

**1.0.1** on [Maven Central](https://central.sonatype.com/artifact/net.wolvy/wolvy-player). The [Flutter](https://github.com/Wolvy-Media-Hub/Wolvy-SDK-Flutter) and [React Native](https://github.com/Wolvy-Media-Hub/Wolvy-SDK-React-Native) SDKs are built on it.

Plays Wolvy's DRM-protected video (DASH and Widevine, through Media3) in your own Android app, with the viewer watermark, screen-capture protection and the account's quality rules, and with the same methods and events as Wolvy's web Player API.

- Android 7.0 (API 24) and later.
- Your app's package name must be on your account's **Allowed apps** (Wolvy dashboard → Settings → Apps). An empty list lets no app play.
- The viewer token is made on **your server**: `POST /v1/videos/{id}/playback-tokens` on the Developer API, or `signViewerToken` in the [PHP](https://github.com/Wolvy-Media-Hub/Wolvy-SDK-PHP) and [Node.js](https://github.com/Wolvy-Media-Hub/Wolvy-SDK-Node) SDKs. Nothing secret goes into the app.

## Install

From Maven Central (`mavenCentral()` and `google()` in your repositories, as in a new Android project):

```kotlin
dependencies {
    implementation("net.wolvy:wolvy-player:1.0.1")
}
```

## Use

```kotlin
val player = WolvyPlayer(context)                 // asks wolvy.net/api/app_render_video with your package name
playerView.player = player                        // a WolvyPlayerView in your layout
player.addListener(object : WolvyPlayerListener {
    override fun onProgress(progress: Progress) {
        if (progress.percent >= 90) markLessonComplete()   // seconds actually watched, each once
    }
    override fun onError(error: WolvyError) = log(error.code.value, error.reason)
})
player.load(WolvyVideo(videoId, accountId, viewerTokenFromYourServer))
// …
playerView.player = null
player.release()
```

`WolvyVideo.fromEmbedUrl(embedUrl)` reads the three values from the `embed_url` that `POST /v1/videos/{id}/playback-tokens` returns.

### Short viewer tokens (recommended)

A viewer token is for the one video it names, and is good until it expires. Keep it short (for example 10 minutes) and give the player a way to get a fresh one from your server:

```kotlin
val video = WolvyVideo(videoId, accountId, tokenFromYourServer) { v ->
    myApi.fetchViewerToken(v.videoId)          // runs on a background thread; signed on your server
}
player.load(video)
```

The player asks for a fresh token before it talks to Wolvy when the one it has expires within a minute (it reads the expiry from the token; only Wolvy verifies it), and once more if Wolvy refuses the token. Without a provider, the token must outlive the viewing: a reload after an error needs it again.

Tokens never leave the SDK in errors: the viewer, licence and CDN tokens are removed from `WolvyError` messages and causes, and the token fields of `PlaybackData` are not readable from app code. Never log the token you pass in.

Create, call and release the player on the main thread.

## What it does for you

| | |
|---|---|
| Screen protection | `WolvyPlayerView` sets `FLAG_SECURE` on the window it is shown in (the Activity's, or that of a Dialog, bottom sheet, popup or React Native `<Modal>` holding it) and nothing plays until that is confirmed; when the view moves to another window it protects that one. **The flag belongs to the whole window:** while the player is on screen, screenshots and recordings of that window are black. If the flag cannot be set, the player refuses (`playback_error`, reason `screen_protection_unavailable`; `retry()` checks the window again). The video surface is a secure `SurfaceView` |
| Quality | Phones with hardware DRM (Widevine L1) get every quality. Phones with software DRM (L2, L3) are offered 480p and below from the start. **Wolvy's licence server decides this:** it never sends the HD keys to software DRM; the SDK only avoids asking for keys it will not get |
| App-Only | When the account has App-Only on, a software-DRM phone gets no keys at all, unless the app is proven ([App protection](#app-protection)): `device_not_supported` (reason `hardware_drm_required`) |
| Recovery | A DRM error steps down to SD once. A stale licence token, a network drop or an expired CDN token: fresh playback data for the same session, then playback resumes at the same position, up to 3 times (counted again after a minute of good playback) |
| Analytics | Every media request carries the playback session id, so watch time and usage appear in your dashboard as for the web player |
| Watermark | The verified viewer id from the token, static or moving, inside the picture, as set in the dashboard |
| Captions | Fetched and drawn by the SDK (WebVTT) |
| Chapters | Marks on the seek bar; `player.videoInfo` has chapters and highlights |
| Look | The account's player colour; quality, captions and speed in a menu. `playerView.showControls = false` for a bare view with your own controls |
| Fullscreen | The button reports `onFullscreenChange(true/false)`; your activity resizes the view (the sample shows how). A fullscreen Activity of its own works too: give its `WolvyPlayerView` the same player; back in the first screen, its view shows the video again (set the same player again, or it does so by itself once the other view is gone), after confirming its own window's protection |

## App protection

Set it up once per app in the dashboard (Settings → Apps → Allowed apps → Protection):
1. paste the SHA-256 of the app signing key from Play Console;
2. upload Wolvy's key in Play Console (Play Integrity API → Classic requests → Response encryption → "Manage and download my response encryption keys");
3. upload the `.enc` file Play Console gives back.

There's nothing to code. The SDK then proves the app before playback with Google Play Integrity, under your own Play Console project and quota. It keeps a signing key for each install in the Android Keystore (never exported, never in backups) and signs every request of a proven app with it, each with a new nonce, so a request seen on the network cannot be replayed or made from another phone. A phone whose Keystore gives no key plays unproven. A proven app plays like Wolvy Player: with App-Only on, also on phones without hardware DRM. Only your app as installed from Google Play is proven; sideloaded or modified copies, rooted phones and emulators are refused. Without the setup, or when the proof fails, the app plays as before, under browser rules, unless you turn on "Only allow apps that prove they are genuine". `State.attested` tells you which applies.

## Offline downloads

A viewer downloads a video in your app and watches it without a connection until its licence ends. The video stays encrypted in the app's private no-backup storage (removed with the app, never in Auto Backup or a device transfer) and plays only on that phone, and only for the viewer it was downloaded for: a token for another viewer streams instead. **Call `removeAll()` when the viewer signs out of your app.** Wolvy decides who may download, never the app:

- **Your account** turns offline on in the dashboard (every Multi-DRM plan) and sets how many days a download plays (7 by default, up to 30), how many devices a viewer may hold downloads on (2 by default) and whether phones with software DRM may download (off by default; then 480p at most).
- **Your server** allows it per viewer: `allow_download: true` (or a number of days) on `POST /v1/videos/{id}/playback-tokens`.
- **Only proven apps** download: set up app protection first (above). A sideloaded or modified app is refused (`attestation_required`).

Declare the download service in `AndroidManifest.xml` (apps that only stream need nothing):

```xml
<uses-permission android:name="android.permission.FOREGROUND_SERVICE" />
<uses-permission android:name="android.permission.FOREGROUND_SERVICE_DATA_SYNC" />
<uses-permission android:name="android.permission.POST_NOTIFICATIONS" />
<application …>
    <service
        android:name="net.wolvy.player.WolvyDownloadService"
        android:exported="false"
        android:foregroundServiceType="dataSync" />
</application>
```

```kotlin
val downloads = WolvyDownloads.get(context)
// Renewals need a fresh token that allows downloads when the one kept with the download has expired.
downloads.tokenProvider = ViewerTokenProvider { video -> myServer.viewerToken(video.videoId, download = true) }
downloads.addListener(object : WolvyDownloadListener {
    override fun onDownloadState(download: WolvyDownload) = showList(downloads.list())
    override fun onDownloadFailed(download: WolvyDownload, error: WolvyError) = showError(error.reason)
})
downloads.download(WolvyVideo(videoId, accountId, tokenWithAllowDownload))   // 720p by default

// Later, online or not: the local copy plays.
player.load(WolvyVideo(videoId, accountId, anyToken))
```

| | |
|---|---|
| `download(video, maxHeight = 720)` | The tallest rendition at or under `maxHeight` (480 at most on software DRM) and its audio and captions. The licence is asked for first, so a refused download uses no bandwidth. Calling it again continues a stopped download or renews a due licence |
| `pause(videoId)`, `resume(videoId)` | `pause` also holds a download that is still being prepared. `resume` continues a paused download and starts a failed one again |
| `remove(videoId)`, `removeAll()` | Deletes the files and the licence, and tells Wolvy (now or when next online), which frees the viewer's device. On Android 9 and earlier the phone cannot delete a stored licence: it stays unused, with nothing to play, until it ends. An id with no download sends no event. Call `removeAll()` on sign-out |
| `tokenProvider`, `clearTokenProviders()` | The provider of fresh tokens for renewals (a video's own `tokenProvider`, given to `download`, comes first). `clearTokenProviders()` forgets them all: call it when the code that registered the providers goes away (a Flutter engine detaches, a React Native bundle reloads) |
| `list()`, `get(videoId)` | `list()` is newest first. `WolvyDownload`: `state` (`queued`, `downloading`, `paused`, `downloaded`, `expired`, `revoked`, `failed`), `percent`, `bytes`, `height`, `expiresAt`, `error` |
| `sync()` | Sends offline plays, deletes revoked downloads and renews due licences. The SDK also does it at start, when the network comes back and after each play |
| Events (`WolvyDownloadListener`) | `onDownloadProgress`, `onDownloadState`, `onDownloadFailed(download, error)`, `onDownloadRemoved(videoId)` |
| Playing | `player.load(video)` plays the local copy when it is downloaded and `video`'s token is for the same viewer, with or without a connection; `load(video, preferDownload = false)` streams |

- **Licence time** counts from the download (or the last renewal), played or not. While the phone is online, the SDK renews it by itself with a token that allows downloads: the one kept with the download while it is valid, the one the video is played with, or `tokenProvider`'s. An active viewer never sees an expiry; a phone that stays offline past the end gets `download_expired` until it is online again. Online, when Wolvy will not renew it (no token that allows downloads, for example), the video streams with the token passed to `load`, and fails only if streaming is refused too.
- **Revocation:** when you remove a viewer's downloads (dashboard, or `DELETE /v1/viewers/{viewer_id}/downloads`), or the viewer may no longer download, the SDK finds it the next time the phone is online (it asks at start, when the network comes back and after each play) and deletes the files (`revoked`). A phone that never comes online keeps playing until its licence ends: that is the limit of offline DRM everywhere.
- **Analytics:** a download is not a view. Plays of a downloaded video are kept on the phone and sent when it is online.
- **Failure reasons:** `offline_not_allowed`, `download_not_allowed`, `device_limit`, `attestation_required`, `viewer_token_required`, `download_not_supported`, `download_revoked`, `download_not_found`, `video_not_found`, `download_expired`, `hardware_drm_required`, `licence_refused`, `storage_full`, `network`, and the server's playback reasons (`app_not_allowed`, `update_required`…).

## API

The web Player API's names, so the same code ideas work in every Wolvy SDK.

| Methods | Notes |
|---|---|
| `load(video, autoplay = true, preferDownload = true)` | Android only: starts a video (`video` may carry a `ViewerTokenProvider`); a downloaded video plays from the phone |
| `play()`, `pause()` | |
| `seek(seconds)` | Returns the time jumped to; `not_ready` before the length is known |
| `mute()`, `unmute()`, `setVolume(0..1)` | |
| `setPlaybackRate(rate)` | 0.5, 0.75, 1, 1.25, 1.5 or 2 |
| `setQuality(height or null)` | A height from `getQualities().available`; null = automatic |
| `setCaptions(language or null)` | A language from `getCaptions().available`; null = off |
| `currentTime`, `duration`, `paused`, `isMuted`, `volume`, `playbackRate` | Properties |
| `getState()`, `getQualities()`, `getCaptions()`, `getProgress()` | |
| `retry()` | Android only: after an error |
| `release()` | The web `destroy()` |

| Events (`WolvyPlayerListener`) | |
|---|---|
| `onReady(state)`, `onPlay`, `onPause`, `onEnded`, `onSeeked` | |
| `onTimeUpdate(currentTime, duration)` | About 4 times a second while playing |
| `onProgress(progress)` | Share of the video's seconds played, each counted once, with one decimal: the same numbers as the web |
| `onVolumeChange`, `onRateChange`, `onQualityChange`, `onCaptionsChange`, `onFullscreenChange` | |
| `onError(error)` | `error.code` is one of the web codes: `network_error`, `playback_error`, `device_not_supported`, `not_ready`, `invalid_argument`, `destroyed`, `failed`; `error.reason` is the server's code (`app_not_allowed`, `viewer_token_required`, `update_required`…) or the device's |
| `onCaptionCue(text)` | Android only, for apps that draw their own captions |

## Another source of playback data

`WolvyPlayer(context, source)` takes any `PlaybackSource`. The default, `AppRenderVideoSource`, posts to `https://wolvy.net/api/app_render_video` with `X-Wolvy-Platform: android`, `X-Wolvy-App-Id` (the package name) and `X-Wolvy-SDK: wolvy-android/<version>`. A source answers with `PlaybackData.fromJson(json)` from an answer of the same shape.

## Build

JDK 17, Android SDK 36:

```bash
./gradlew :wolvy-player:testDebugUnitTest :wolvy-player:assembleRelease :sample:assembleRelease
```

`sample/` is a small app that plays the `embed_url` you paste and logs every event, with Download, Remove and List buttons for offline downloads; add `net.wolvy.player.sample` to a test account's Allowed apps. Downloads need a proven app: `-PsampleAppId=<a package set up in Play Console> -PsampleVersionCode=N -PuploadKeyProps=/path/upload.properties` and `:sample:bundleRelease` make a bundle for Play's internal testing.

Other Wolvy SDKs: [web](https://github.com/Wolvy-Media-Hub/Wolvy-SDK) · [PHP](https://github.com/Wolvy-Media-Hub/Wolvy-SDK-PHP) · [Node.js](https://github.com/Wolvy-Media-Hub/Wolvy-SDK-Node) · [iOS](https://github.com/Wolvy-Media-Hub/Wolvy-SDK-iOS) · [Flutter](https://github.com/Wolvy-Media-Hub/Wolvy-SDK-Flutter) · [React Native](https://github.com/Wolvy-Media-Hub/Wolvy-SDK-React-Native)

## Licence

Apache License 2.0 ([LICENSE](LICENSE)).
