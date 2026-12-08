# Changelog

## 1.0.0

- **The first stable release.** From here the public API follows semantic versioning: nothing breaks before 2.0.0.
- **Offline downloads.** `WolvyDownloads` downloads a video (one rendition at or under a ceiling, 720p by default, with its audio and captions) into the app's private storage with a persistent Widevine licence, and `WolvyPlayer.load` plays the local copy with or without a connection (`preferDownload = false` streams). Wolvy decides who may download: the account's offline setting (Multi-DRM plans), `allow_download` in the viewer token, proven apps only (app protection), a device limit per viewer, and software-DRM phones only if the account allows them (480p at most).
- The licence is fetched before any media, so a refusal costs no bandwidth. Licences count from the download and are renewed by the SDK when the phone is online and more than half of the time is used (each renewal is one licence at the DRM provider). `WolvyDownloads.tokenProvider` gives a fresh token for that.
- `remove` deletes the files and the licence and tells Wolvy, which frees the device; revocations (dashboard, `DELETE /v1/viewers/{viewer_id}/downloads`, or the right ended) delete the files the next time the phone is online. No licence release request is sent.
- Plays of downloaded videos are kept on the phone and reported to Wolvy's analytics (`app_offline_sync`), signed with the download's report key; a download itself is not a view.
- Apps that download declare `WolvyDownloadService` (foreground service, `dataSync`) and its permissions; apps that only stream need nothing new. New download reasons: `offline_not_allowed`, `download_not_allowed`, `device_limit`, `download_not_supported`, `download_revoked`, `download_not_found`, `download_expired`, `storage_full`.
- Depends on `androidx.media3:media3-database` 1.11.1 (the download index).

## 0.2.0

- **App protection.** When the account sets up protection for the app (dashboard: Settings → Protection → Allowed apps → Protection), the app proves it is genuine before playback with the customer's own Google Play Integrity (a Classic request under the project linked in the app's Play Console). Wolvy answers a 6-hour app key, and the SDK signs `app_render_video` and every licence request with it. A proven app is treated like Wolvy Player: with App-Only on it plays on phones with software DRM too. Wolvy's checks are Wolvy Player's: installed from Google Play, no rooted phone, emulator or unlocked bootloader, and the signing certificate the customer listed.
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
