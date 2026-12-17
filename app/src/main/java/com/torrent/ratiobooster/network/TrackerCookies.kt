package com.torrent.ratiobooster.network

import android.webkit.CookieManager
import com.torrent.ratiobooster.data.AppPreferences
import java.net.URL

object TrackerCookies {
    fun forUrl(target: URL, preferences: AppPreferences): String {
        val feed = try {
            URL(preferences.rssFeedUrl)
        } catch (_: Exception) {
            return ""
        }
        val webCookies = if (isSkTorrentHttps(target)) {
            CookieManager.getInstance().getCookie(target.toExternalForm()).orEmpty()
        } else ""
        return select(target, feed, preferences.cookieHeader, webCookies)
    }

    internal fun select(target: URL, feed: URL, manual: String, webCookies: String): String {
        if (target.protocol != "https" || feed.protocol != "https" ||
            !target.host.equals(feed.host, ignoreCase = true) ||
            effectivePort(target) != effectivePort(feed)
        ) return ""
        if (isSkTorrentHttps(target)) {
            if (hasSession(webCookies)) return webCookies
        }
        return manual
    }

    internal fun hasSession(cookies: String): Boolean {
        val entries = cookies.split(';').mapNotNull { cookie ->
            val parts = cookie.trim().split('=', limit = 2)
            if (parts.size == 2 && parts[1].isNotBlank()) parts[0] else null
        }.toSet()
        return "uid" in entries && "pass" in entries
    }

    internal fun isSkTorrentHttps(url: URL): Boolean =
        url.protocol == "https" && url.host.equals("sktorrent.eu", ignoreCase = true) &&
            effectivePort(url) == 443

    private fun effectivePort(url: URL): Int = if (url.port == -1) url.defaultPort else url.port
}
