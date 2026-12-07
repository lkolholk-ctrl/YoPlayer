package com.yoopen.yandex

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import java.io.File

/**
 * [YandexMusicApi] implementation. Owns the [YandexAuthStore] (token +
 * account state) and builds a fresh transport [YandexMusicClient] from the
 * stored token for every call, so a changed token takes effect immediately.
 *
 * All suspend functions are main-safe: blocking network work runs on
 * Dispatchers.IO here, so callers (including the MediaSession callback and
 * the player engine) can call the API from any dispatcher.
 */
internal class YandexMusicApiImpl(
    context: Context,
    http: OkHttpClient? = null,
) : YandexMusicApi {

    private val httpClient: OkHttpClient = http ?: YandexMusicClient.defaultHttpClient()
    private val auth = YandexAuthStore(context, httpClient)

    override val isConnected: StateFlow<Boolean> = auth.isConnected
    override val accountLabel: StateFlow<String?> = auth.displayLabel
    override val hasPlus: StateFlow<Boolean> = auth.hasPlus
    override val quality: StateFlow<YandexQuality> = auth.quality

    override fun setQuality(quality: YandexQuality) = auth.setQuality(quality)

    override fun effectiveQuality(): YandexQuality = auth.effectiveQuality()

    override fun hasToken(): Boolean = auth.hasToken()

    override fun extractTokenFromUrl(url: String?): String? =
        YandexTokenExtractor.accessTokenFrom(url)

    override fun isAuthErrorUrl(url: String?): Boolean =
        YandexTokenExtractor.isAuthError(url)

    override suspend fun connect(token: String): String = auth.connect(token)

    override fun disconnect() = auth.disconnect()

    override suspend fun refreshAccountInfo() = auth.refreshAccountInfo()

    private fun requireClient(): YandexMusicClient =
        auth.clientOrNull()
            ?: throw YandexUnauthorizedException("No Yandex token saved")

    override suspend fun fetchAccount(): YandexAccount {
        val client = requireClient()
        return withContext(Dispatchers.IO) { client.fetchAccount() }
    }

    override suspend fun searchTracks(query: String, page: Int): List<YandexTrack> {
        val client = requireClient()
        return withContext(Dispatchers.IO) { client.searchTracks(query, page) }
    }

    override suspend fun searchAll(query: String): YandexSearchResults {
        val client = requireClient()
        return withContext(Dispatchers.IO) { client.searchAll(query) }
    }

    override suspend fun fetchTrack(trackId: String): YandexTrack? {
        val client = requireClient()
        return withContext(Dispatchers.IO) {
            client.fetchTracksByIds(listOf(trackId)).firstOrNull()
        }
    }

    override suspend fun fetchTracksByIds(trackIds: List<String>): List<YandexTrack> {
        val client = requireClient()
        return withContext(Dispatchers.IO) { client.fetchTracksByIds(trackIds) }
    }

    override suspend fun resolveStream(
        trackId: String,
        quality: YandexQuality,
    ): YandexStream? {
        val client = requireClient()
        return withContext(Dispatchers.IO) { client.getStreamInfo(trackId, quality) }
    }

    override suspend fun downloadTrack(
        trackId: String,
        dest: File,
        quality: YandexQuality,
        onProgress: (Float) -> Unit,
        shouldAbort: () -> Boolean,
    ): YandexStream {
        val client = requireClient()
        return withContext(Dispatchers.IO) {
            client.downloadTrackToFileStreaming(trackId, dest, quality, onProgress, shouldAbort)
        }
    }
}
