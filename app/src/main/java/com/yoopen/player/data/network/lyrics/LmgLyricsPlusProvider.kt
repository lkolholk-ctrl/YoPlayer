package com.yoopen.player.data.network.lyrics

import com.yoopen.player.data.model.Lyrics
import com.yoopen.player.utils.LyricsUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import timber.log.Timber
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

/**
 * Independent TTML provider (QQ Music bridge) ported from LMG-AM-Lyrics.
 * Returns syllable-timed TTML parsed into YoPlayer's [Lyrics] model, or null if unavailable.
 */
object LmgLyricsPlusProvider {
    private const val TAG = "LmgLyricsPlusProvider"
    private const val BASE_URL = "https://qq.gsgit.org"
    private const val API_KEY = ""

    private val httpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .callTimeout(14, TimeUnit.SECONDS)
            .build()
    }

    suspend fun fetchLyrics(
        title: String,
        artist: String,
        durationMs: Long,
        language: String? = null,
    ): Lyrics? = withContext(Dispatchers.IO) {
        if (title.isBlank()) return@withContext null
        val rawTtml = fetchRawTtml(title, artist, durationMs, language) ?: return@withContext null
        val parsed = runCatching { LyricsUtils.parseLyrics(rawTtml) }.getOrNull() ?: return@withContext null
        if (parsed.synced.isNullOrEmpty() && parsed.plain.isNullOrEmpty()) return@withContext null
        parsed.copy(areFromRemote = true)
    }

    private suspend fun fetchRawTtml(
        title: String,
        artist: String,
        durationMs: Long,
        language: String?,
    ): String? {
        val url = runCatching {
            "$BASE_URL/v2/lyrics/ttml".toHttpUrl().newBuilder()
                .addQueryParameter("title", title.trim())
                .addQueryParameter("artist", artist.trim())
                .addQueryParameter("lang", language?.trim()?.takeIf(String::isNotBlank) ?: "all")
                .apply {
                    if (durationMs > 0L) addQueryParameter("duration", (durationMs / 1000L).toString())
                }
                .build()
        }.getOrNull() ?: return null

        Timber.tag(TAG).d("Fetching TTML for title='%s' artist='%s' durSec=%d", title, artist, durationMs / 1000L)

        return suspendCancellableCoroutine { continuation ->
            val request = Request.Builder()
                .url(url)
                .header("Accept", "text/plain, application/xml, application/ttml+xml, */*")
                .header("User-Agent", "YoPlayer/1.0")
                .apply {
                    if (API_KEY.isNotBlank()) {
                        header("X-API-Key", API_KEY)
                    }
                }
                .build()
            val call = httpClient.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    Timber.tag(TAG).d("Fetch failed: %s: %s", e.javaClass.simpleName, e.message)
                    if (continuation.isActive) continuation.resume(null)
                }

                override fun onResponse(call: Call, response: Response) {
                    val valid = runCatching {
                        response.use { resp ->
                            if (!resp.isSuccessful) return@use null
                            val body = resp.body?.string().orEmpty()
                            val trimmed = body.trimStart()
                            val isTtml = trimmed.startsWith("<tt", ignoreCase = true) ||
                                (trimmed.startsWith("<?xml", ignoreCase = true) &&
                                    trimmed.contains("<tt", ignoreCase = true))
                            if (isTtml && body.isNotBlank()) body else null
                        }
                    }.getOrNull()
                    Timber.tag(TAG).d("Response status=%d bytes=%d", response.code, valid?.length ?: -1)
                    if (continuation.isActive) continuation.resume(valid)
                }
            })
        }
    }
}
