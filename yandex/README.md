# Yandex Music backend module (`:yandex`)

Independent backend for Yandex Music in YoPlayer — authorization, search,
streaming and downloads. **No UI in this module**: the sign-in dialog and
the search UI are the app's job (friend's part).

## License boundary

This module is code by Stanislav (lkolholk-ctrl). It is **not** derived from
YoPlayer's GPL-3.0 code and contains no YoPlayer code. The application talks
to it only through the `YandexMusicApi` interface
(`com.yoopen.yandex.YandexMusicApi`); the module never imports anything from
`com.yoopen.player`. The network logic is a port of Stanislav's working
implementation in LiquidMusicGlass (`data/yandex`).

## Public API

`YandexMusicApi.create(context)` → `YandexMusicApi` (Hilt: see
`com.yoopen.player.di.YandexModule` in `:app`).

- `connect(token)` — validate an OAuth token against the API, store it
  encrypted. The token comes from the Yandex OAuth flow
  (`response_type=token`): the WebView sign-in reads it from the redirect
  URL fragment with `extractTokenFromUrl(url)`. Guide:
  https://github.com/MarshalX/yandex-music-api/discussions/513
- `fetchAccount()` — session check, `GET /account/status` (uid, login,
  display name, Yandex Plus status).
- `searchTracks(query)` / `searchAll(query)` — classic `search?text=…`
  (from the reference, verified working 07.12.2026; the 2026.11.4 APK only
  ships `search/instant/mixed`, whose parameter names are not recoverable
  from the dex).
- `fetchTrack(id)` / `fetchTracksByIds(ids)` — `POST /tracks`.
- `resolveStream(trackId, quality)` — direct signed URL:
  `tracks/{id}/download-info` → best bitrate (mp3 320 / aac 256);
  LOSSLESS goes through `/get-file-info` with an HMAC signature and falls
  back to the best lossy variant when FLAC is unavailable.
- `downloadTrack(trackId, dest, quality, onProgress, shouldAbort)` —
  streaming download to a file, up to 5 attempts.
- `quality` / `setQuality` / `effectiveQuality()` — NORMAL (mp3 ~192) /
  HIGH (best lossy) / LOSSLESS (FLAC, Plus only; degrades to HIGH without
  Plus).

The token lives in `EncryptedSharedPreferences` (AES-256, Android Keystore)
and is never logged or returned to callers. All suspend functions are
main-safe (network runs on Dispatchers.IO internally).

## How a Yandex track reaches the player

The app side (`:app`, `com.yoopen.player.data.yandex.YandexPlaybackResolver`)
maps a Yandex track to a `MediaItem` with mediaId `ym_<id>` and the direct
stream URL as its URI. `MusicService` resolves `ym_` items to fresh URLs
when the session sets the queue, and `DualPlayerEngine.resolveMediaItem`
re-resolves them when preloading the next track — download-info URLs are
short-lived, so they are never cached. See the resolver for details.

## Not in this module (yet)

Likes, user playlists, artist/album pages, rotor/wave ("Моя волна"), clips,
discovery/landing — all exist in the LiquidMusicGlass reference and can be
ported the same way if the app needs them. `account/about` (seen in the APK
strings) is not used: its response shape is unknown from static analysis,
while `account/status` from the reference is verified working.
