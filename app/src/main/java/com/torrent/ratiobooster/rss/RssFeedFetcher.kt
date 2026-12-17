package com.torrent.ratiobooster.rss

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.torrent.ratiobooster.data.AppPreferences
import com.torrent.ratiobooster.model.TorrentItem
import com.torrent.ratiobooster.network.AndroidNetworkConstraintChecker
import com.torrent.ratiobooster.network.TrackerCookies
import java.net.HttpURLConnection
import java.net.URL

class RssFeedFetcher(private val context: Context) {
    fun fetch(preferences: AppPreferences, feedUrl: String = preferences.rssFeedUrl): List<TorrentItem> {
        require(feedUrl.isNotBlank()) { "Configure an RSS feed in Settings" }
        check(AndroidNetworkConstraintChecker(context).canTransferData(preferences.wifiOnly)) {
            "Network unavailable or Wi-Fi required"
        }
        val url = URL(feedUrl)
        require(url.protocol == "https" || url.protocol == "http") { "Unsupported RSS URL" }
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        val network = connectivity.activeNetwork ?: error("No network")
        if (preferences.wifiOnly) {
            val capabilities = connectivity.getNetworkCapabilities(network)
            check(capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true) { "Wi-Fi required" }
        }
        val connection = network.openConnection(url) as HttpURLConnection
        connection.instanceFollowRedirects = false
        connection.connectTimeout = 10_000
        connection.readTimeout = 10_000
        connection.setRequestProperty("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64)")
        val cookie = TrackerCookies.forUrl(url, preferences)
        if (cookie.isNotEmpty()) {
            connection.setRequestProperty("Cookie", cookie)
        }
        try {
            val code = connection.responseCode
            check(code in 200..299) { "RSS request returned HTTP $code" }
            return connection.inputStream.use { RssFeedParser().parse(it) }
        } finally {
            connection.disconnect()
        }
    }
}
