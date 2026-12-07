package com.yoopen.yandex

import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * Yandex Music API transport (port of Stanislav's LiquidMusicGlass
 * YandexMusicClient). Blocking — call only from Dispatchers.IO (the
 * [YandexMusicApiImpl] facade does that). Token is fixed per instance;
 * create a new instance when the token changes.
 *
 * Ported core: account/status, search (track + all), POST /tracks,
 * download-info, FLAC via /get-file-info, streaming file download.
 * NOT ported (out of scope for this module): likes, user playlists,
 * artist/album pages, rotor/wave, clips, discovery/landing — port from the
 * reference if the app ever needs them.
 *
 * Search note: this uses the classic `search?text=…` from the reference
 * (verified working 07.12.2026). The 2026.11.4 APK only ships
 * `search/instant/mixed?withLikesCount=true` as a string, but its 12 query
 * parameter names are not recoverable from the dex (Retrofit annotations
 * are not readable statically).
 */
internal class YandexMusicClient(
    private val oauthToken: String,
    private val http: OkHttpClient = defaultHttpClient(),
) {
    init {
        require(oauthToken.isNotBlank()) { "Yandex OAuth token is required" }
    }

    /** Token check: GET /account/status. Throws [YandexUnauthorizedException] on 401/403. */
    fun fetchAccount(): YandexAccount {
        val root = getJson("$API/account/status")
        val result = root.optJSONObject("result")
            ?: throw YandexMusicException("Empty account/status")
        val account = result.optJSONObject("account")
            ?: throw YandexMusicException("No account in status")
        val uid = account.optLong("uid", 0L)
        if (uid == 0L) throw YandexUnauthorizedException("Invalid token (no uid)")
        return YandexAccount(
            uid = uid,
            login = account.optString("login").takeIf { it.isNotBlank() },
            displayName = account.optJSONObject("displayName")
                ?.optString("name")
                ?.takeIf { it.isNotBlank() }
                ?: account.optString("fullName").takeIf { it.isNotBlank() },
            hasPlus = result.optJSONObject("plus")?.optBoolean("hasPlus", false) ?: false,
        )
    }

    /** Full track objects by ids: POST /tracks, form `track-ids=id[:albumId],…`. */
    fun fetchTracksByIds(trackIds: List<String>): List<YandexTrack> {
        if (trackIds.isEmpty()) return emptyList()
        val root = postForm(
            "$API/tracks",
            mapOf("track-ids" to trackIds.joinToString(","), "with-positions" to "false")
        )
        val arr = root.optJSONArray("result") ?: return emptyList()
        return arr.mapTracks()
    }

    /** Track search: GET /search?type=track. */
    fun searchTracks(query: String, page: Int = 0): List<YandexTrack> {
        val q = query.trim()
        if (q.isEmpty()) return emptyList()
        val url = "$API/search?text=${urlEncode(q)}&type=track&page=$page&nocorrect=false"
        val root = getJson(url)
        val results = root.optJSONObject("result")
            ?.optJSONObject("tracks")
            ?.optJSONArray("results")
            ?: return emptyList()
        return results.mapTracks()
    }

    /** Search across tracks / artists / albums / playlists: GET /search?type=all. */
    fun searchAll(query: String): YandexSearchResults {
        val q = query.trim()
        if (q.isEmpty()) return YandexSearchResults(emptyList(), emptyList(), emptyList(), emptyList())
        val result = getJson("$API/search?text=${urlEncode(q)}&type=all&page=0&nocorrect=false")
            .optJSONObject("result")
            ?: return YandexSearchResults(emptyList(), emptyList(), emptyList(), emptyList())

        val tracks = result.optJSONObject("tracks")?.optJSONArray("results")?.mapTracks() ?: emptyList()

        val artists = ArrayList<YandexArtistBrief>()
        result.optJSONObject("artists")?.optJSONArray("results")?.let { arr ->
            for (i in 0 until arr.length()) {
                val a = arr.optJSONObject(i) ?: continue
                val id = a.optLong("id", -1L)
                if (id < 0) continue
                artists += YandexArtistBrief(
                    id = id,
                    name = a.optString("name").ifBlank { "Artist" },
                    coverUrl = coverUriToUrl(
                        a.optJSONObject("cover")?.optString("uri")?.takeIf { it.isNotBlank() },
                        size = "200x200"
                    ),
                )
            }
        }

        val albums = ArrayList<YandexAlbumBrief>()
        result.optJSONObject("albums")?.optJSONArray("results")?.let { arr ->
            for (i in 0 until arr.length()) {
                parseAlbumBrief(arr.optJSONObject(i) ?: continue)?.let { albums += it }
            }
        }

        val playlists = ArrayList<YandexPlaylistBrief>()
        result.optJSONObject("playlists")?.optJSONArray("results")?.let { arr ->
            for (i in 0 until arr.length()) {
                val p = arr.optJSONObject(i) ?: continue
                val kind = p.optLong("kind", -1L)
                val uid = p.optJSONObject("owner")?.optLong("uid", -1L) ?: -1L
                if (kind < 0 || uid < 0) continue
                playlists += YandexPlaylistBrief(
                    ownerUid = uid,
                    kind = kind,
                    title = p.optString("title").ifBlank { "Playlist" },
                    trackCount = p.optInt("trackCount", 0),
                    coverUrl = playlistCoverUrl(p),
                )
            }
        }

        return YandexSearchResults(tracks, artists, albums, playlists)
    }

    /**
     * `tracks_download_info(id, get_direct_links=True)`.
     * Best bitrate first. Lossy path (mp3/aac); FLAC is separate
     * via [getLosslessInfo].
     */
    fun getDownloadInfo(trackId: String): List<YandexStream> {
        val bare = trackId.substringBefore(":")
        val root = getJson("$API/tracks/$bare/download-info")
        val arr = root.optJSONArray("result") ?: return emptyList()
        val out = ArrayList<YandexStream>(arr.length())
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            val infoUrl = item.optString("downloadInfoUrl")
            if (infoUrl.isBlank()) continue
            val direct = resolveDirectLink(infoUrl) ?: continue
            out += YandexStream(
                codec = item.optString("codec", "mp3"),
                bitrateInKbps = item.optInt("bitrateInKbps", 0),
                directLink = direct,
            )
        }
        return out.sortedByDescending { it.bitrateInKbps }
    }

    /**
     * Direct link for the chosen quality:
     *  - LOSSLESS → FLAC via /get-file-info (falls back to best lossy);
     *  - HIGH     → best bitrate from download-info (mp3 320 / aac 256);
     *  - NORMAL   → mp3 closest to 192 (saves traffic/storage).
     * FLAC requires an active Plus subscription — the server will not serve
     * lossless without it.
     */
    fun getStreamInfo(trackId: String, quality: YandexQuality): YandexStream? {
        if (quality == YandexQuality.LOSSLESS) {
            getLosslessInfo(trackId)?.let { return it }
            // No lossless (no Plus / track has no FLAC) — degrade to best lossy.
        }
        val infos = getDownloadInfo(trackId)
        return when (quality) {
            YandexQuality.NORMAL ->
                infos.filter { it.codec.equals("mp3", ignoreCase = true) }
                    .minByOrNull { kotlin.math.abs(it.bitrateInKbps - 192) }
                    ?: infos.firstOrNull()
            else -> infos.firstOrNull() // HIGH or LOSSLESS fallback = best available
        }
    }

    /**
     * FLAC lossless: /get-file-info with an HMAC-signed parameter set.
     *
     * Scheme (reverse of the official mobile client, same class of known
     * constant as the md5 salt for lossy links):
     * sign = base64(HMAC_SHA256(SIGN_SECRET, ts+trackId+quality+codecs_without_commas+transports))
     * without the last character. transports=raw → the response carries a
     * direct (not encrypted) file link. Returns null when lossless is
     * unavailable.
     */
    private fun getLosslessInfo(trackId: String): YandexStream? {
        val bare = trackId.substringBefore(":")
        val ts = System.currentTimeMillis() / 1000
        val quality = "lossless"
        val codecs = "flac,aac,he-aac,mp3,aac-preview,mp3-preview"
        val transports = "raw"
        val message = "$ts$bare$quality${codecs.replace(",", "")}$transports"
        val sign = hmacSha256Base64(SIGN_SECRET, message).dropLast(1)
        val url = "$API/get-file-info?ts=$ts&trackId=${urlEncode(bare)}" +
            "&quality=$quality&codecs=${urlEncode(codecs)}" +
            "&transports=$transports&sign=${urlEncode(sign)}"
        val di = try {
            getJson(url).optJSONObject("result")?.optJSONObject("downloadInfo")
        } catch (_: Exception) {
            null
        } ?: return null
        val direct = di.optString("url").ifBlank {
            di.optJSONArray("urls")?.optString(0).orEmpty()
        }
        if (direct.isBlank()) return null
        return YandexStream(
            codec = di.optString("codec", "flac"),
            bitrateInKbps = di.optInt("bitrate", 0),
            directLink = direct,
        )
    }

    /**
     * Download a track streaming straight to [dest] — no full-file buffering
     * in memory, real byte progress. Up to 5 attempts. [shouldAbort] is
     * checked between chunks: abort throws [YandexDownloadCancelledException]
     * without retries. Returns the metadata of the chosen variant.
     */
    fun downloadTrackToFileStreaming(
        trackId: String,
        dest: File,
        quality: YandexQuality = YandexQuality.HIGH,
        onProgress: (Float) -> Unit = {},
        shouldAbort: () -> Boolean = { false },
    ): YandexStream {
        var last: Exception? = null
        repeat(5) { attempt ->
            try {
                val best = getStreamInfo(trackId, quality)
                    ?: throw YandexMusicException("No download-info for track $trackId")
                downloadUrlToFile(best.directLink, dest, onProgress, shouldAbort)
                return best
            } catch (e: YandexDownloadCancelledException) {
                throw e
            } catch (e: Exception) {
                last = e
                if (attempt < 4) Thread.sleep(1000L)
            }
        }
        throw (last ?: YandexMusicException("Download failed for $trackId"))
    }

    /** Download cover bytes (when a URL is available). */
    fun downloadCoverBytes(coverUrl: String): ByteArray? = try {
        downloadUrl(coverUrl)
    } catch (_: Exception) {
        null
    }

    // ── HTTP ─────────────────────────────────────────────────

    private fun authorizedRequest(url: String): Request =
        Request.Builder()
            .url(url)
            .header("Authorization", "OAuth $oauthToken")
            .header("User-Agent", USER_AGENT)
            .header("Accept", "application/json")
            .header("X-Yandex-Music-Client", CLIENT_VERSION)
            .get()
            .build()

    private fun getJson(url: String): JSONObject {
        http.newCall(authorizedRequest(url)).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (resp.code == 401 || resp.code == 403) {
                // No body, no token — secrets stay out of UI/logs
                throw YandexUnauthorizedException("HTTP ${resp.code}: unauthorized")
            }
            if (!resp.isSuccessful) {
                // Path only, no Authorization, no raw body dump (may contain PII)
                throw YandexMusicException("HTTP ${resp.code} for ${safePath(url)}")
            }
            return JSONObject(body)
        }
    }

    private fun postForm(url: String, form: Map<String, String>): JSONObject {
        val body = okhttp3.FormBody.Builder().apply {
            form.forEach { (k, v) -> add(k, v) }
        }.build()
        val req = Request.Builder()
            .url(url)
            .header("Authorization", "OAuth $oauthToken")
            .header("User-Agent", USER_AGENT)
            .header("Accept", "application/json")
            .header("X-Yandex-Music-Client", CLIENT_VERSION)
            .post(body)
            .build()
        http.newCall(req).execute().use { resp ->
            val text = resp.body?.string().orEmpty()
            if (resp.code == 401 || resp.code == 403) {
                throw YandexUnauthorizedException("HTTP ${resp.code}: unauthorized")
            }
            if (!resp.isSuccessful) {
                throw YandexMusicException("HTTP ${resp.code} for ${safePath(url)}")
            }
            return JSONObject(text)
        }
    }

    private fun safePath(url: String): String =
        try {
            val u = java.net.URI(url)
            u.path ?: url
        } catch (_: Exception) {
            "request"
        }

    private fun downloadUrl(url: String): ByteArray {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .get()
            .build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw YandexMusicException("Download HTTP ${resp.code}")
            return resp.body?.bytes() ?: throw YandexMusicException("Empty body")
        }
    }

    /** Stream a response body to a file in 64 KB chunks with byte progress. */
    private fun downloadUrlToFile(
        url: String,
        dest: File,
        onProgress: (Float) -> Unit,
        shouldAbort: () -> Boolean,
    ) {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .get()
            .build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw YandexMusicException("Download HTTP ${resp.code}")
            val body = resp.body ?: throw YandexMusicException("Empty body")
            val total = body.contentLength()
            dest.parentFile?.mkdirs()
            body.byteStream().use { input ->
                dest.outputStream().use { output ->
                    val buf = ByteArray(64 * 1024)
                    var read = 0L
                    while (true) {
                        if (shouldAbort()) throw YandexDownloadCancelledException()
                        val n = input.read(buf)
                        if (n < 0) break
                        output.write(buf, 0, n)
                        read += n
                        if (total > 0) {
                            onProgress((read.toDouble() / total).toFloat().coerceIn(0f, 1f))
                        }
                    }
                }
            }
        }
    }

    /**
     * yandex_music DownloadInfo.get_direct_link:
     * sign = md5("XGRlBW9FXlekgbPrRHuSiA" + path[1:] + s)
     */
    private fun resolveDirectLink(downloadInfoUrl: String): String? {
        val req = Request.Builder()
            .url(downloadInfoUrl)
            .header("User-Agent", USER_AGENT)
            .get()
            .build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return null
            val raw = resp.body?.string().orEmpty()
            if (raw.isBlank()) return null

            val host: String
            val path: String
            val ts: String
            val s: String
            if (raw.trimStart().startsWith("{")) {
                val j = JSONObject(raw)
                host = j.optString("host")
                path = j.optString("path")
                ts = j.optString("ts")
                s = j.optString("s")
            } else {
                host = xmlTag(raw, "host") ?: return null
                path = xmlTag(raw, "path") ?: return null
                ts = xmlTag(raw, "ts") ?: return null
                s = xmlTag(raw, "s") ?: return null
            }
            if (host.isBlank() || path.isBlank() || ts.isBlank() || s.isBlank()) return null
            val pathForSign = if (path.startsWith("/")) path.drop(1) else path
            val sign = md5Hex(SALT + pathForSign + s)
            return "https://$host/get-mp3/$sign/$ts$path"
        }
    }

    // ── JSON parsing ─────────────────────────────────────────

    private fun JSONArray.mapTracks(): List<YandexTrack> {
        val out = ArrayList<YandexTrack>(length())
        for (i in 0 until length()) {
            val o = optJSONObject(i) ?: continue
            parseTrack(o)?.let { out += it }
        }
        return out
    }

    private fun parseTrack(o: JSONObject): YandexTrack? {
        val id = o.opt("id")?.toString() ?: return null
        val title = o.optString("title").ifBlank { return null }
        val artistsArr = o.optJSONArray("artists") ?: JSONArray()
        val artists = ArrayList<YandexArtist>(artistsArr.length())
        for (i in 0 until artistsArr.length()) {
            val a = artistsArr.optJSONObject(i) ?: continue
            val name = a.optString("name")
            if (name.isBlank()) continue
            artists += YandexArtist(
                id = a.optLong("id").takeIf { a.has("id") },
                name = name,
            )
        }
        val duration = o.optLong("durationMs", o.optLong("duration_ms", 0L))
        val album0 = o.optJSONArray("albums")?.optJSONObject(0)
        val albumId = album0?.opt("id")?.toString()
        val albumTitle = album0?.optString("title")?.takeIf { it.isNotBlank() }
        val fullId = if (albumId != null) "$id:$albumId" else id
        val coverUri = o.optString("coverUri").ifBlank {
            album0?.optString("coverUri").orEmpty()
        }
        val coverUrl = coverUriToUrl(coverUri)
        return YandexTrack(
            id = fullId,
            title = title,
            artists = artists,
            durationMs = duration,
            available = o.optBoolean("available", true),
            albumTitle = albumTitle,
            coverUrl = coverUrl,
        )
    }

    private fun parseAlbumBrief(o: JSONObject): YandexAlbumBrief? {
        val id = o.optLong("id", -1L)
        if (id < 0) return null
        return YandexAlbumBrief(
            id = id,
            title = o.optString("title").ifBlank { "Album" },
            artistName = o.optJSONArray("artists")?.optJSONObject(0)?.optString("name"),
            coverUrl = coverUriToUrl(o.optString("coverUri").takeIf { it.isNotBlank() }, size = "300x300"),
            year = o.optInt("year", 0).takeIf { it > 0 },
        )
    }

    /** Playlist cover: single (`cover.uri`) or mosaic (`itemsUri[0]`). */
    private fun playlistCoverUrl(o: JSONObject): String? {
        val cover = o.optJSONObject("cover") ?: return null
        val uri = cover.optString("uri").ifBlank {
            cover.optJSONArray("itemsUri")?.optString(0).orEmpty()
        }
        return coverUriToUrl(uri.takeIf { it.isNotBlank() }, size = "400x400")
    }

    // 700x700 is enough for the full player artwork and Palette;
    // 200x200 looked blurry in the full player.
    private fun coverUriToUrl(coverUri: String?, size: String = "700x700"): String? {
        if (coverUri.isNullOrBlank()) return null
        val path = coverUri.replace("%%", size)
        return if (path.startsWith("http")) path else "https://$path"
    }

    companion object {
        private const val API = "https://api.music.yandex.net"
        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"
        // Client version from the reference (verified working 07.12.2026).
        // The 2026.11.4 APK ships 24026592; the server still accepts 24023621.
        private const val CLIENT_VERSION = "YandexMusicAndroid/24023621"
        private const val SALT = "XGRlBW9FXlekgbPrRHuSiA"
        // /get-file-info (FLAC) signing key. Reverse of the mobile client —
        // the same class of known constant as SALT for lossy links.
        private const val SIGN_SECRET = "kzqU4XhfCaY6B6JTHODeq5"

        private fun hmacSha256Base64(secret: String, message: String): String {
            val mac = javax.crypto.Mac.getInstance("HmacSHA256")
            mac.init(javax.crypto.spec.SecretKeySpec(secret.toByteArray(Charsets.UTF_8), "HmacSHA256"))
            val digest = mac.doFinal(message.toByteArray(Charsets.UTF_8))
            return java.util.Base64.getEncoder().encodeToString(digest)
        }

        fun defaultHttpClient(): OkHttpClient =
            OkHttpClient.Builder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(30, TimeUnit.SECONDS)
                .callTimeout(60, TimeUnit.SECONDS)
                .followRedirects(true)
                .followSslRedirects(true)
                .build()

        private fun md5Hex(s: String): String {
            val dig = MessageDigest.getInstance("MD5").digest(s.toByteArray(Charsets.UTF_8))
            return dig.joinToString("") { "%02x".format(it) }
        }

        private fun urlEncode(s: String): String =
            java.net.URLEncoder.encode(s, Charsets.UTF_8.name())

        private fun xmlTag(xml: String, tag: String): String? {
            val open = "<$tag>"
            val close = "</$tag>"
            val i = xml.indexOf(open)
            if (i < 0) return null
            val start = i + open.length
            val j = xml.indexOf(close, start)
            if (j < 0) return null
            return xml.substring(start, j).trim()
        }
    }
}
