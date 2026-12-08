package com.yoopen.player.presentation.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.yoopen.player.data.model.Song
import com.yoopen.player.data.yandex.YandexPlaybackResolver
import com.yoopen.yandex.YandexMusicApi
import com.yoopen.yandex.YandexTrack
import com.yoopen.yandex.YandexUnauthorizedException
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * Yandex Music UI state: sign-in (manual OAuth token only, no WebView) and
 * track search. All network work goes through the independent :yandex
 * module ([YandexMusicApi]); playback goes through [YandexPlaybackResolver].
 * Mirrors [SoulseekViewModel]: the search screen owns the query text, this
 * view model owns the results.
 */
@HiltViewModel
class YandexViewModel @Inject constructor(
    private val api: YandexMusicApi,
    private val playbackResolver: YandexPlaybackResolver,
) : ViewModel() {

    /** True when a token is stored (the session may still be dead — see [refreshAccountInfo]). */
    val isConnected: StateFlow<Boolean> = api.isConnected

    /** Account label for UI ("login" / display name / "uid …"), null when signed out. */
    val accountLabel: StateFlow<String?> = api.accountLabel

    /** True when the linked account has an active Yandex Plus subscription. */
    val hasPlus: StateFlow<Boolean> = api.hasPlus

    private val _isSearching = MutableStateFlow(false)
    val isSearching: StateFlow<Boolean> = _isSearching.asStateFlow()

    private val _tracks = MutableStateFlow<List<YandexTrack>>(emptyList())
    val tracks: StateFlow<List<YandexTrack>> = _tracks.asStateFlow()

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    /** Track search via GET /search?type=all (searchAll().tracks). A blank query clears the results. */
    fun search(query: String) {
        val q = query.trim()
        if (q.isBlank()) {
            _tracks.value = emptyList()
            _error.value = null
            return
        }
        viewModelScope.launch {
            _isSearching.value = true
            _error.value = null
            // NOTE: type=track (searchTracks) fails against the API; type=all
            // (searchAll) is the path verified working in LiquidMusicGlass,
            // so search goes through searchAll and only its tracks are shown.
            runCatching { api.searchAll(q).tracks }
                .onSuccess { _tracks.value = it }
                .onFailure { e ->
                    _tracks.value = emptyList()
                    _error.value = when (e) {
                        is YandexUnauthorizedException -> "Токен недействителен — войдите в Яндекс Музыку снова"
                        else -> "Не удалось выполнить поиск"
                    }
                }
            _isSearching.value = false
        }
    }

    /**
     * Validate [token] against the API and store it encrypted on success.
     * Returns the account label on success. The token is never exposed.
     */
    suspend fun connect(token: String): Result<String> = runCatching { api.connect(token) }

    /** Forget the token and the cached account info. */
    fun disconnect() = api.disconnect()

    /** Refresh cached account info (label, Plus status) with the stored token. */
    fun refreshAccountInfo() {
        viewModelScope.launch { runCatching { api.refreshAccountInfo() } }
    }

    /** Playable [Song] for a search result (fresh direct URL), or null. */
    suspend fun resolveSong(track: YandexTrack): Song? = playbackResolver.resolveSong(track)
}
