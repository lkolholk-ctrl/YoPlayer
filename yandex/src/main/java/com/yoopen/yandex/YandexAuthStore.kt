package com.yoopen.yandex

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient

/**
 * Yandex Music OAuth token storage + "connected" state.
 * (Port of Stanislav's LiquidMusicGlass YandexAuthRepository, as an
 * instantiable class instead of an object; no legacy-plaintext migration —
 * this app never stored a token in plaintext.)
 *
 * The token:
 *  - lives in [EncryptedSharedPreferences] (AES-256, key in the Android Keystore);
 *  - is **never** written to logcat / exception messages;
 *  - is never handed outside this module (only a ready [YandexMusicClient]).
 *
 * Token guide: https://github.com/MarshalX/yandex-music-api/discussions/513
 */
internal class YandexAuthStore(
    context: Context,
    private val http: OkHttpClient,
) {

    private val appContext: Context = context.applicationContext

    private val prefs: SharedPreferences? = openSecurePrefs(appContext)

    private val _isConnected = MutableStateFlow(false)
    val isConnected: StateFlow<Boolean> = _isConnected.asStateFlow()

    private val _displayLabel = MutableStateFlow<String?>(null)
    /** Login or display name for a "Connected as …" label (not the token). */
    val displayLabel: StateFlow<String?> = _displayLabel.asStateFlow()

    private val _hasPlus = MutableStateFlow(false)
    /** Active Yandex Plus subscription — full tracks won't download without it. */
    val hasPlus: StateFlow<Boolean> = _hasPlus.asStateFlow()

    private val _quality = MutableStateFlow(YandexQuality.HIGH)
    /** Selected stream/download quality (persisted). */
    val quality: StateFlow<YandexQuality> = _quality.asStateFlow()

    init {
        val has = !readTokenRaw().isNullOrBlank()
        _isConnected.value = has
        _displayLabel.value = if (has) readLabel() else null
        _hasPlus.value = has && prefs?.getBoolean(KEY_PLUS, false) == true
        _quality.value = prefs?.getString(KEY_QUALITY, null)
            ?.let { runCatching { YandexQuality.valueOf(it) }.getOrNull() }
            ?: YandexQuality.HIGH
        // Only the fact of a stored token — never its value
        Log.i(TAG, if (has) "session restored (encrypted)" else "no saved session")
    }

    fun setQuality(q: YandexQuality) {
        _quality.value = q
        prefs?.edit()?.putString(KEY_QUALITY, q.name)?.apply()
    }

    /** Effective quality: LOSSLESS is only available with Plus, otherwise HIGH. */
    fun effectiveQuality(): YandexQuality {
        val q = _quality.value
        return if (q == YandexQuality.LOSSLESS && !_hasPlus.value) YandexQuality.HIGH else q
    }

    fun hasToken(): Boolean = !readTokenRaw().isNullOrBlank()

    /** uid of the linked account (for `/users/{uid}/…` endpoints), or null. */
    fun uidOrNull(): Long? = prefs?.getLong(KEY_UID, 0L)?.takeIf { it != 0L }

    /**
     * Client with the current token, or null.
     * The token itself is never exposed — only a ready [YandexMusicClient].
     */
    fun clientOrNull(): YandexMusicClient? {
        val t = readTokenRaw() ?: return null
        return YandexMusicClient(t, http)
    }

    /**
     * Validate [token] against the API and store it in encrypted prefs on success.
     * @return account label (login / display name / uid) — **not** the token.
     */
    suspend fun connect(token: String): String = withContext(Dispatchers.IO) {
        val clean = token.trim()
        if (clean.isBlank()) throw YandexMusicException("Empty token")

        // Only the fact of the attempt is logged — never the token
        Log.i(TAG, "connect: validating token…")

        val client = YandexMusicClient(clean, http)
        val account = try {
            client.fetchAccount()
        } catch (e: YandexUnauthorizedException) {
            Log.w(TAG, "connect: rejected (unauthorized)")
            throw e
        } catch (e: Exception) {
            // API/network error class only, no token
            Log.w(TAG, "connect: failed (${e.javaClass.simpleName})")
            throw e
        }

        val label = account.displayName
            ?: account.login
            ?: "uid ${account.uid}"

        val p = prefs ?: throw YandexMusicException("Auth storage not initialized")
        p.edit()
            .putString(KEY_TOKEN, clean)
            .putLong(KEY_UID, account.uid)
            .putString(KEY_LOGIN, account.login)
            .putString(KEY_DISPLAY, account.displayName)
            .putBoolean(KEY_PLUS, account.hasPlus)
            .apply()

        _isConnected.value = true
        _displayLabel.value = label
        _hasPlus.value = account.hasPlus
        Log.i(TAG, "connect: ok (uid=${account.uid}, plus=${account.hasPlus})")
        label
    }

    /**
     * Refresh the cached account info (label, Yandex Plus status) with the
     * stored token. Plus can expire/appear after sign-in — call when entering
     * the Yandex screen. A network error keeps the cache; a 401 signs out.
     */
    suspend fun refreshAccountInfo() = withContext(Dispatchers.IO) {
        val client = clientOrNull() ?: return@withContext
        val account = try {
            client.fetchAccount()
        } catch (e: YandexUnauthorizedException) {
            Log.w(TAG, "refresh: token no longer valid")
            disconnect()
            return@withContext
        } catch (_: Exception) {
            return@withContext
        }
        prefs?.edit()
            ?.putLong(KEY_UID, account.uid)
            ?.putString(KEY_LOGIN, account.login)
            ?.putString(KEY_DISPLAY, account.displayName)
            ?.putBoolean(KEY_PLUS, account.hasPlus)
            ?.apply()
        _displayLabel.value = account.displayName
            ?: account.login
            ?: "uid ${account.uid}"
        _hasPlus.value = account.hasPlus
    }

    fun disconnect() {
        prefs?.edit()?.clear()?.apply()
        _isConnected.value = false
        _displayLabel.value = null
        _hasPlus.value = false
        Log.i(TAG, "disconnected")
    }

    // ── storage helpers ──────────────────────────────────────

    /**
     * Only EncryptedSharedPreferences — **no** plaintext fallback.
     * If the Keystore is unavailable, prefs stays null: connect() fails with
     * an error and the token is never written to disk.
     */
    private fun openSecurePrefs(context: Context): SharedPreferences? {
        return try {
            val masterKey = MasterKey.Builder(context)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()
            EncryptedSharedPreferences.create(
                context,
                PREFS_SECURE,
                masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
            )
        } catch (e: Exception) {
            Log.e(TAG, "EncryptedSharedPreferences unavailable (${e.javaClass.simpleName}) — token will not be stored")
            null
        }
    }

    /** Read the token. Only inside this class — never exported. */
    private fun readTokenRaw(): String? =
        prefs?.getString(KEY_TOKEN, null)?.takeIf { it.isNotBlank() }

    private fun readLabel(): String? {
        val p = prefs ?: return null
        if (p.getString(KEY_TOKEN, null).isNullOrBlank()) return null
        return p.getString(KEY_DISPLAY, null)?.takeIf { it.isNotBlank() }
            ?: p.getString(KEY_LOGIN, null)?.takeIf { it.isNotBlank() }
            ?: p.getLong(KEY_UID, 0L).takeIf { it != 0L }?.let { "uid $it" }
    }

    companion object {
        private const val TAG = "YandexAuth"

        /** Encrypted prefs name (values encrypted at rest). */
        private const val PREFS_SECURE = "yandex_music_auth_secure"

        private const val KEY_TOKEN = "oauth_token"
        private const val KEY_UID = "account_uid"
        private const val KEY_LOGIN = "account_login"
        private const val KEY_DISPLAY = "account_display_name"
        private const val KEY_PLUS = "account_has_plus"
        private const val KEY_QUALITY = "stream_quality"
    }
}
