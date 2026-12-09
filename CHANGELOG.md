# Changelog

## 1.0.1

Fixes; no change to the API.

- **App protection.** Releasing a player while the app is being proven (the phone rotates, the viewer leaves the screen) no longer leaves the app unproven for five minutes.
- When Wolvy is busy while the app proves itself (HTTP 429 or 5xx), the SDK tries again after 30 seconds instead of ten minutes.
- A proven app on a phone with software DRM and App-Only on now recovers from DRM errors as usual, instead of stopping with `hardware_drm_required`.
- **Offline downloads.** A download that Android resumes after the app's process ended now gets its CDN headers, so it no longer fails.
- A download started while the app is in the background, when Android does not let the SDK start the download service, now runs in the app's process instead of staying queued.
- `dl` in the viewer token counts only as `true` or a whole number of days from 1 to 30, as Wolvy checks it. Any other value is no download right, so the SDK no longer sends a renewal that Wolvy would answer by revoking the download.
- The report of offline plays and deletions goes on with your other accounts when one account's report fails, stays under the size Wolvy accepts, and dates plays on Wolvy's clock, so a phone whose clock is wrong no longer loses them.
- Each play of a downloaded video counts its own seconds: playing again after the end no longer reports the first play's seconds a second time.
- Online, a downloaded video whose licence ended and that Wolvy will not renew (for example, no token that allows downloads) streams with the token passed to `load`. The player fails only if streaming is refused too, with that error. Offline it still fails with `download_expired`.
- A download that failed after Wolvy opened it is still reported as deleted after an app restart, so the viewer's device is freed.
- The first state event of a new download is `queued` (or `paused`), not `failed`. `pause()` while a download is being prepared now holds it. Download, remove and download again in quick succession now keeps the second download.
- A refused licence on a software-DRM phone is `licence_refused`, not `hardware_drm_required`.
- `download()` on a downloaded video always sends a state event, also when its renewal fails.
- A licence time that the phone's DRM module does not report is no longer read as expired.
- As on iOS: `resume()` of a failed download starts it again, `remove()` of an id with no download sends no event, and `list()` is newest first, downloads still being prepared included.

## 1.0.0

- **The first stable release.** From here the public API follows semantic versioning: nothing breaks before 2.0.0.
- **Offline downloads.** `WolvyDownloads` downloads a video (one rendition at or under a ceiling, 720p by default, with its audio and captions) into the app's private no-backup storage with a persistent Widevine licence, and `WolvyPlayer.load` plays the local copy with or without a connection (`preferDownload = false` streams). Wolvy decides who may download: the account's offline setting (Multi-DRM plans), `allow_download` in the viewer token, proven apps only (app protection), a device limit per viewer, and software-DRM phones only if the account allows them (480p at most).
- The licence is fetched before any media, so a refused download uses no bandwidth. Licences count from the download and are renewed by the SDK while the phone is online. `WolvyDownloads.tokenProvider` gives a fresh token for that.
- `remove` deletes the files and the licence (the licence on Android 10 and later) and tells Wolvy, which frees the device; revocations (dashboard, `DELETE /v1/viewers/{viewer_id}/downloads`, or the right ended) delete the files the next time the phone is online.
- Plays of downloaded videos are kept on the phone and reported to Wolvy's analytics when the phone is online; a download itself is not a view.
- Apps that download declare `WolvyDownloadService` (foreground service, `dataSync`) and its permissions; apps that only stream need nothing new. New download reasons: `offline_not_allowed`, `download_not_allowed`, `device_limit`, `download_not_supported`, `download_revoked`, `download_not_found`, `download_expired`, `storage_full`.
- Depends on `androidx.media3:media3-database` 1.11.1 (the download index).
- **Device key.** App protection signs with a P-256 key the SDK creates for each install in the Android Keystore (never exported, never in backups). `app_attest` proves the app for that key, and the app key Wolvy answers is a public id bound to it, with no secret. `app_render_video`, every Widevine licence request and the offline report are signed with the device key over their exact body, each with a new nonce, so a request seen on the network cannot be replayed or made elsewhere. Licence requests are signed as Media3 makes them, so retries and renewals sign their own (streaming and offline licences). A phone whose Keystore gives no key plays unproven. The device a download belongs to is derived from this key.
- Downloaded videos, the list of downloads and the download database are kept in the app's no-backup storage, so they are never in Auto Backup or a device transfer, and the SDK's download index is its own table, apart from any Media3 downloads of the app.
- A downloaded video plays only for the viewer it was downloaded for (the viewer in the token passed to `load`); another viewer streams. Call `WolvyDownloads.removeAll()` when the viewer signs out.
- `WolvyDownloads.clearTokenProviders()` forgets the per-video and global token providers, for wrappers whose script side reloads.
- Screen protection follows the window that shows the video: a player in a Dialog, bottom sheet, popup or React Native `<Modal>` protects that window, and re-checks when attached to another one. Only the view the video is drawn in counts as protecting it, and `retry()` does not clear a `screen_protection_unavailable` error (it checks the window again).
- Playback answers are checked: the media server must be a single host label, values sent in headers cannot contain line breaks, and kept numbers must be finite (`bad_answer` otherwise). CDN headers are sent only to Wolvy's CDN. An unexpected error during a download is reported as that download's failure instead of stopping the app.
- CDN headers stay on Wolvy's CDN through redirects too: media requests (streaming and downloads) follow redirects themselves, at most 20 and never to another protocol, and a hop to any other host is sent without them.
- A licence request always goes to the licence address of the playback answer, never to one a manifest names, for unproven apps as well; a custom source's licence headers go nowhere else.
- App protection follows Wolvy's clock: the SDK learns how far the phone's clock is off when its app key is issued, so a phone whose clock is wrong by minutes or hours still signs requests Wolvy accepts and renews its key on time instead of at every request.
- One app proof per process: every `WolvyPlayer` and `WolvyDownloads` share the key for an account (one Play Integrity request, not one per player), and a caller that needs it while it is being proven waits for that proof.
- A player given to a second view (a fullscreen Activity of its own, say) comes back: setting the same player again, or the first view coming back on screen once the other is gone, shows the video there again, after that window's protection is confirmed. A view taken off its window lets the player go, and screen protection holds no Activity, so a closed screen is not kept in memory.
- Removing a download, or its revocation, while its licence is being renewed no longer leaves the new licence on the phone (Android 10 and later) or lets it play once.
- `retry()` after a failed load keeps the `preferDownload` choice of that `load`.
- `clearTokenProviders()` also covers a renewal already under way: a provider is looked up again right before it is asked, so none is asked after the clear.
- Answers are read up to 1 MiB (captions up to 4 MiB) and nested at most 64 deep; a larger or deeper answer fails that request (`bad_answer`), and a stack overflow or out-of-memory error while an answer is read in the background fails that request or download instead of ending the app.

## 0.2.0

- **App protection.** When the account sets up protection for the app (dashboard: Settings → Apps → Allowed apps → Protection), the app proves it is genuine before playback with the customer's own Google Play Integrity (a Classic request under the project linked in the app's Play Console). Wolvy answers a 6-hour app key, and the SDK signs `app_render_video` and every licence request with it. A proven app is treated like Wolvy Player: with App-Only on it plays on phones with software DRM too. Wolvy's checks are Wolvy Player's: installed from Google Play, no rooted phone, emulator or unlocked bootloader, and the signing certificate the customer listed.
- Without the setup, or when the proof fails (no Google Play services, a refusal), the app plays unproven, as in 0.1.0, unless the account only allows proven apps. New error reasons: `attestation_required`, `device_compromised` (code `device_not_supported`), `app_not_genuine`, `attestation_failed`.
- `State.attested` and `PlaybackData.attested`; `AppRenderVideoSource(context, sdk, apiBase)` for wrappers (the `String` constructor does not prove the app).
- Depends on `com.google.android.play:integrity` 1.5.0.

## 0.1.0

First release of `net.wolvy:wolvy-player`.

- `WolvyPlayer` and `WolvyPlayerView` on Media3 1.11.1: Wolvy's Widevine playback through `wolvy.net/api/app_render_video`, with the app's package name checked against the account's Allowed apps.
- The web Player API's methods, events and error codes; `load` and `retry` for apps; `onCaptionCue` for apps that draw their own captions.
- Short viewer tokens: `WolvyVideo` takes a `ViewerTokenProvider`, asked before a token expires and once if Wolvy refuses it. Tokens are removed from error messages and causes.
- Screen protection: `FLAG_SECURE` on the player's window (counted per window, so several views and a hand-over between views keep it on) and a secure video surface; nothing plays until it is confirmed.
- Quality by DRM level: every quality on Widevine L1, 480p and below on L2 and L3; App-Only accounts refuse software DRM (`hardware_drm_required`).
- Recovery: one step down to SD on a licence error; fresh playback data and a resume at the same position after a network drop or an expired token (3 times, counted again after a minute of good playback).
- Viewer watermark (static or moving), WebVTT captions, chapter marks, the account's player colour, a quality, captions and speed menu, and a bare view without controls.
- Android 7.0 (API 24) and later. Apache License 2.0.
