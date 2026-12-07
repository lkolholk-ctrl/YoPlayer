/*
 * Yandex Music backend module — code by Stanislav (lkolholk-ctrl).
 *
 * This module is an independent component: it is NOT derived from YoPlayer's
 * GPL-3.0 code and contains no YoPlayer code. The application talks to it
 * only through the YandexMusicApi interface below. The network logic is a
 * port of Stanislav's working implementation in LiquidMusicGlass
 * (data/yandex: YandexMusicClient / YandexAuthRepository /
 * YandexTokenExtractor), adapted to a self-contained module.
 *
 * Auth: OAuth token of the user's own Yandex account
 * (Authorization: OAuth <token>). Full tracks and FLAC require an active
 * Yandex Plus subscription — the API reports it via [YandexMusicApi.hasPlus].
 * The token is stored only in EncryptedSharedPreferences and is never
 * logged or returned to callers.
 */
package com.yoopen.yandex

import android.content.Context
import kotlinx.coroutines.flow.StateFlow
import okhttp3.OkHttpClient
import java.io.File
import java.io.IOException

/** Stream/download quality preset. FLAC requires a Yandex Plus subscription. */
enum class YandexQuality { NORMAL, HIGH, LOSSLESS }

open class YandexMusicException(message: String, cause: Throwable? = null) :
    IOException(message, cause)

class YandexUnauthorizedException(message: String) : YandexMusicException(message)

/** Download aborted by the caller — not an error, do not retry. */
class YandexDownloadCancelledException : YandexMusicException("Download cancelled")

data class YandexAccount(
    val uid: Long,
    val login: String?,
    val displayName: String?,
    /** Active Yandex Plus subscription — without it the API gives no full tracks / FLAC. */
    val hasPlus: Boolean = false,
)

data class YandexArtist(val id: Long?, val name: String)

data class YandexTrack(
    val id: String,
    val title: String,
    val artists: List<YandexArtist>,
    val durationMs: Long,
    val available: Boolean = true,
    val albumTitle: String? = null,
    /** HTTPS cover URL (size already substituted), or null. */
    val coverUrl: String? = null,
) {
    val artistsLine: String get() = artists.joinToString(", ") { it.name }
    val bareTrackId: String get() = id.substringBefore(":")
}

data class YandexStream(
    val codec: String,
    val bitrateInKbps: Int,
    /** Signed direct URL to the audio file (short-lived — resolve fresh per playback). */
    val directLink: String,
)

data class YandexAlbumBrief(
    val id: Long,
    val title: String,
    val artistName: String?,
    val coverUrl: String?,
    val year: Int?,
)

data class YandexArtistBrief(val id: Long, val name: String, val coverUrl: String?)

data class YandexPlaylistBrief(
    val ownerUid: Long,
    val kind: Long,
    val title: String,
    val trackCount: Int,
    val coverUrl: String?,
)

data class YandexSearchResults(
    val tracks: List<YandexTrack>,
    val artists: List<YandexArtistBrief>,
    val albums: List<YandexAlbumBrief>,
    val playlists: List<YandexPlaylistBrief>,
)

/**
 * Public API of the Yandex Music backend.
 *
 * All suspend functions are main-safe: network work runs on Dispatchers.IO
 * internally. [YandexUnauthorizedException] means the token is missing,
 * expired or rejected — the caller should ask the user to sign in again.
 * Network/API failures surface as [YandexMusicException].
 */
interface YandexMusicApi {

    /** True when a token is stored (session may still be dead — see [refreshAccountInfo]). */
    val isConnected: StateFlow<Boolean>

    /** Account label for UI ("login" / display name / "uid …"), null when signed out. */
    val accountLabel: StateFlow<String?>

    /** True when the linked account has an active Yandex Plus subscription. */
    val hasPlus: StateFlow<Boolean>

    /** Selected stream/download quality (persisted). */
    val quality: StateFlow<YandexQuality>

    fun setQuality(quality: YandexQuality)

    /** Effective quality: LOSSLESS degrades to HIGH without Plus. */
    fun effectiveQuality(): YandexQuality

    fun hasToken(): Boolean

    /** access_token from an OAuth redirect URL fragment, or null. */
    fun extractTokenFromUrl(url: String?): String?

    /** True when Yandex returned an authorization error in the URL fragment. */
    fun isAuthErrorUrl(url: String?): Boolean

    /**
     * Validate [token] against the API and store it encrypted on success.
     * @return account label (login / display name / uid) — never the token.
     * @throws YandexUnauthorizedException when the token is rejected.
     */
    suspend fun connect(token: String): String

    /** Forget the token and the cached account info. */
    fun disconnect()

    /**
     * Refresh cached account info (label, Plus status) with the stored token.
     * A network error keeps the cache; a 401 signs out.
     */
    suspend fun refreshAccountInfo()

    /** Check the stored token: GET /account/status. */
    suspend fun fetchAccount(): YandexAccount

    /** Track search: GET /search?type=track. */
    suspend fun searchTracks(query: String, page: Int = 0): List<YandexTrack>

    /** Search across tracks / artists / albums / playlists: GET /search?type=all. */
    suspend fun searchAll(query: String): YandexSearchResults

    /** One track by id ("123" or "123:456" with album id), or null. */
    suspend fun fetchTrack(trackId: String): YandexTrack?

    /** Full track objects by ids: POST /tracks. */
    suspend fun fetchTracksByIds(trackIds: List<String>): List<YandexTrack>

    /**
     * Direct stream URL for a track at [quality].
     * LOSSLESS tries FLAC via /get-file-info and falls back to the best lossy
     * variant when FLAC is unavailable (no Plus / no FLAC master).
     * Returns null when no playable variant exists.
     */
    suspend fun resolveStream(
        trackId: String,
        quality: YandexQuality = YandexQuality.HIGH,
    ): YandexStream?

    /**
     * Download a track streaming straight to [dest] (no full-file buffering),
     * with real byte progress and up to 5 attempts. [shouldAbort] is checked
     * between chunks; abort throws [YandexDownloadCancelledException].
     * Returns the metadata of the chosen variant (codec/bitrate).
     */
    suspend fun downloadTrack(
        trackId: String,
        dest: File,
        quality: YandexQuality = YandexQuality.HIGH,
        onProgress: (Float) -> Unit = {},
        shouldAbort: () -> Boolean = { false },
    ): YandexStream

    companion object {
        /** Create the API. [http] overrides the module's default OkHttp client. */
        fun create(context: Context, http: OkHttpClient? = null): YandexMusicApi =
            YandexMusicApiImpl(context, http)
    }
}
