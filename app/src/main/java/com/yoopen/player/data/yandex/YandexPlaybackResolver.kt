package com.yoopen.player.data.yandex

import androidx.media3.common.MediaItem
import com.yoopen.player.data.model.Song
import com.yoopen.player.utils.MediaItemBuilder
import com.yoopen.yandex.YandexMusicApi
import com.yoopen.yandex.YandexQuality
import com.yoopen.yandex.YandexStream
import com.yoopen.yandex.YandexTrack
import timber.log.Timber
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * App-side bridge between the Yandex backend module (:yandex) and the
 * player. A Yandex track is a [MediaItem] with mediaId `ym_<id>` whose URI
 * is a fresh direct stream URL resolved through [YandexMusicApi].
 *
 * Yandex tracks are NOT library songs: they never enter Room/MediaStore.
 * The session ([com.yoopen.player.data.service.MusicService]) resolves
 * `ym_` items when the queue is set, and
 * [com.yoopen.player.data.service.player.DualPlayerEngine.resolveMediaItem]
 * re-resolves them when preloading the next track — download-info URLs are
 * signed and short-lived, so they are resolved fresh every time and never
 * cached. Only track *metadata* is cached in memory.
 *
 * All functions are main-safe: the API switches to Dispatchers.IO
 * internally. A failed resolution returns null — callers keep the original
 * item untouched, exactly like an unknown library id.
 */
@Singleton
class YandexPlaybackResolver @Inject constructor(
    private val api: YandexMusicApi,
) {
    companion object {
        private const val TAG = "YandexPlayback"

        /** MediaId prefix for Yandex tracks, mirroring the reference (`ym_<id>`). */
        const val MEDIA_ID_PREFIX = "ym_"

        fun isYandexMediaId(mediaId: String): Boolean = mediaId.startsWith(MEDIA_ID_PREFIX)

        fun mediaIdFor(trackId: String): String = MEDIA_ID_PREFIX + trackId

        /** Track ref for the API: "123" or "123:456" (id:albumId). */
        fun trackRefForMediaId(mediaId: String): String = mediaId.removePrefix(MEDIA_ID_PREFIX)

        fun mimeTypeForCodec(codec: String): String = when (codec.lowercase()) {
            "flac" -> "audio/flac"
            "aac", "he-aac" -> "audio/mp4"
            else -> "audio/mpeg"
        }
    }

    /** In-memory metadata cache (id → track). Stream URLs are never cached. */
    private val trackCache = ConcurrentHashMap<String, YandexTrack>()

    /**
     * Fresh playable [MediaItem] for a `ym_` mediaId, or null when the track
     * cannot be resolved (no token / no Plus for the requested quality /
     * network error / unknown id).
     */
    suspend fun resolveMediaItem(
        mediaId: String,
        quality: YandexQuality? = null,
    ): MediaItem? {
        if (!isYandexMediaId(mediaId)) return null
        val track = fetchTrackCached(trackRefForMediaId(mediaId)) ?: return null
        return buildMediaItem(track, quality ?: api.effectiveQuality())
    }

    /**
     * [MediaItem] for an already-fetched search result. Resolves a fresh
     * direct URL; returns null when no playable variant exists.
     */
    suspend fun buildMediaItem(
        track: YandexTrack,
        quality: YandexQuality = YandexQuality.HIGH,
    ): MediaItem? {
        val stream = runCatching { api.resolveStream(track.id, quality) }
            .onFailure { error ->
                Timber.tag(TAG).w(error, "resolveStream failed for track=%s", track.id)
            }
            .getOrNull() ?: return null
        return buildMediaItem(track, stream)
    }

    /**
     * [Song] for an already-fetched search result, with a fresh direct URL.
     * Null when no playable variant exists. The Song id is `ym_<id>`, so the
     * player re-resolves the URL through [resolveMediaItem] on track change.
     * Use this to hand a Yandex track to `PlayerViewModel.playSongs`.
     */
    suspend fun resolveSong(
        track: YandexTrack,
        quality: YandexQuality? = null,
    ): Song? {
        val stream = runCatching { api.resolveStream(track.id, quality ?: api.effectiveQuality()) }
            .onFailure { error ->
                Timber.tag(TAG).w(error, "resolveStream failed for track=%s", track.id)
            }
            .getOrNull() ?: return null
        return buildSong(track, stream)
    }

    /** [Song] for a track with an already-resolved [stream]. No network. */
    fun buildSong(track: YandexTrack, stream: YandexStream): Song {
        return Song(
            id = mediaIdFor(track.id),
            title = track.title,
            artist = track.artistsLine.ifBlank { "Unknown" },
            artistId = -1L,
            album = track.albumTitle.orEmpty(),
            albumId = -1L,
            path = "",
            contentUriString = stream.directLink,
            albumArtUriString = track.coverUrl,
            duration = track.durationMs,
            mimeType = mimeTypeForCodec(stream.codec),
            bitrate = stream.bitrateInKbps.takeIf { it > 0 },
            sampleRate = null,
        )
    }

    /** [MediaItem] for a track with an already-resolved [stream]. No network. */
    fun buildMediaItem(track: YandexTrack, stream: YandexStream): MediaItem {
        // Reuses the app's exact item conventions (extras, artwork, playlist
        // tags): an https content URI passes through playbackUri untouched,
        // and the mime type is kept for non-local media.
        return MediaItemBuilder.build(buildSong(track, stream))
    }

    /** Streaming file download through the backend module (UI: Downloads). */
    suspend fun downloadTrack(
        trackId: String,
        dest: File,
        quality: YandexQuality? = null,
        onProgress: (Float) -> Unit = {},
        shouldAbort: () -> Boolean = { false },
    ): YandexStream = api.downloadTrack(
        trackId = trackId,
        dest = dest,
        quality = quality ?: api.effectiveQuality(),
        onProgress = onProgress,
        shouldAbort = shouldAbort,
    )

    private suspend fun fetchTrackCached(trackRef: String): YandexTrack? {
        trackCache[trackRef]?.let { return it }
        val track = runCatching { api.fetchTrack(trackRef) }
            .onFailure { error ->
                Timber.tag(TAG).w(error, "fetchTrack failed for ref=%s", trackRef)
            }
            .getOrNull() ?: return null
        trackCache[trackRef] = track
        return track
    }
}
