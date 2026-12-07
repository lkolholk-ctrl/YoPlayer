package com.yoopen.yandex

/**
 * Parse the OAuth redirect URL of the built-in Yandex sign-in.
 *
 * The `response_type=token` OAuth flow returns the token in the URL
 * fragment: `https://music.yandex.ru/#access_token=…`. The fragment never
 * leaves for the server — only the client sees the token.
 * (Port of Stanislav's LiquidMusicGlass YandexTokenExtractor.)
 */
object YandexTokenExtractor {

    /** access_token from the URL fragment, or null when absent. */
    fun accessTokenFrom(url: String?): String? {
        if (url == null) return null
        val fragment = url.substringAfter('#', "")
        if (fragment.isBlank()) return null
        return fragment.split('&')
            .firstOrNull { it.startsWith("access_token=") }
            ?.substringAfter('=')
            ?.takeIf { it.isNotBlank() }
            ?.let { raw ->
                runCatching { java.net.URLDecoder.decode(raw, "UTF-8") }.getOrDefault(raw)
            }
    }

    /** True when Yandex returned an authorization error (`#error=access_denied&…`). */
    fun isAuthError(url: String?): Boolean {
        val fragment = url?.substringAfter('#', "") ?: return false
        if (fragment.isBlank()) return false
        return fragment.split('&').any { it.startsWith("error=") }
    }
}
