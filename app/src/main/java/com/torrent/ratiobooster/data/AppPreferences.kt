package com.torrent.ratiobooster.data

import android.content.Context
import android.content.SharedPreferences
import android.os.Environment
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import com.torrent.ratiobooster.engine.DownloadFilterConfig
import com.torrent.ratiobooster.model.TorrentItem

class AppPreferences(context: Context) {
    private val appContext = context.applicationContext
    private val prefs: SharedPreferences = appContext.getSharedPreferences("ratio_booster_prefs", Context.MODE_PRIVATE)
    private val secureCredentials = SecureCredentials(prefs)
    private val gson = Gson()

    var storageLimitGb: Double
        get() = prefs.getFloat("storage_limit_gb", 10.0f).toDouble()
        set(value) { prefs.edit().putFloat("storage_limit_gb", value.toFloat()).apply() }

    var wifiOnly: Boolean
        get() = prefs.getBoolean("wifi_only", true)
        set(value) { prefs.edit().putBoolean("wifi_only", value).apply() }

    var downloadLimitKbps: Int
        get() = prefs.getInt("download_limit_kbps", 0)
        set(value) { prefs.edit().putInt("download_limit_kbps", value.coerceIn(0, 2_147_483)).apply() }

    var uploadLimitKbps: Int
        get() = prefs.getInt("upload_limit_kbps", 0)
        set(value) { prefs.edit().putInt("upload_limit_kbps", value.coerceIn(0, 2_147_483)).apply() }

    var rssFeedUrl: String
        get() = prefs.getString("rss_feed_url", "https://sktorrent.eu/torrent/rss.php") ?: "https://sktorrent.eu/torrent/rss.php"
        set(value) = synchronized(lock) {
            val editor = prefs.edit().putString("rss_feed_url", value)
            if (value != rssFeedUrl) {
                editor.remove("rss_check_time").remove("rss_check_started")
                    .remove("rss_check_success").remove("rss_check_count")
            }
            editor.apply()
        }

    fun recordRssCheck(feedUrl: String, startedAt: Long, successful: Boolean, count: Int = 0) = synchronized(lock) {
        if (feedUrl != rssFeedUrl || startedAt < prefs.getLong("rss_check_started", 0L)) return@synchronized
        prefs.edit().putLong("rss_check_started", startedAt)
            .putLong("rss_check_time", System.currentTimeMillis())
            .putBoolean("rss_check_success", successful)
            .putInt("rss_check_count", count.coerceAtLeast(0))
            .apply()
    }

    fun lastRssCheck(): RssCheckStatus? = synchronized(lock) {
        val timestamp = prefs.getLong("rss_check_time", 0L)
        if (timestamp == 0L) null else RssCheckStatus(
            timestamp, prefs.getBoolean("rss_check_success", false), prefs.getInt("rss_check_count", 0)
        )
    }

    var trackerUid: String
        get() = secureCredentials.get("tracker_uid")
        set(value) { secureCredentials.put("tracker_uid", value) }

    var trackerPass: String
        get() = secureCredentials.get("tracker_pass")
        set(value) { secureCredentials.put("tracker_pass", value) }

    val cookieHeader: String
        get() {
            val uid = trackerUid.trim()
            val pass = trackerPass.trim()
            return if (uid.isNotEmpty() && pass.isNotEmpty()) {
                "uid=$uid; pass=$pass"
            } else ""
        }

    var autoPruneEnabled: Boolean
        get() = prefs.getBoolean("auto_prune_enabled", true)
        set(value) { prefs.edit().putBoolean("auto_prune_enabled", value).apply() }

    var autoDownloadEnabled: Boolean
        get() = prefs.getBoolean("auto_download_enabled", true)
        set(value) { prefs.edit().putBoolean("auto_download_enabled", value).apply() }

    var minimumSeeders: Int
        get() = prefs.getInt("minimum_seeders", 5)
        set(value) { prefs.edit().putInt("minimum_seeders", value.coerceAtLeast(0)).apply() }

    var minimumLeecherRatio: Double
        get() = prefs.getFloat("minimum_leecher_ratio", 0.0f).toDouble()
        set(value) { prefs.edit().putFloat("minimum_leecher_ratio", value.coerceAtLeast(0.0).toFloat()).apply() }

    var maximumSizeGb: Double
        get() = prefs.getFloat("maximum_size_gb", 50.0f).toDouble()
        set(value) { prefs.edit().putFloat("maximum_size_gb", value.coerceAtLeast(0.1).toFloat()).apply() }

    var includeKeywords: String
        get() = prefs.getString("include_keywords", "") ?: ""
        set(value) { prefs.edit().putString("include_keywords", value).apply() }

    var excludeKeywords: String
        get() = prefs.getString("exclude_keywords", "cam, ts, telesync, screener") ?: "cam, ts, telesync, screener"
        set(value) { prefs.edit().putString("exclude_keywords", value).apply() }

    var whitelistKeywords: String
        get() = prefs.getString("whitelist_keywords", "") ?: ""
        set(value) { prefs.edit().putString("whitelist_keywords", value).apply() }

    var favoriteKeywords: String
        get() = prefs.getString("favorite_keywords", "") ?: ""
        set(value) { prefs.edit().putString("favorite_keywords", value).apply() }

    var preferSeries: Boolean
        get() = prefs.getBoolean("prefer_series", true)
        set(value) { prefs.edit().putBoolean("prefer_series", value).apply() }

    /** Ratio 10+ mode: only top-potential candidates, capped active torrents. */
    var ratio10Enabled: Boolean
        get() = prefs.getBoolean("ratio10_enabled", true)
        set(value) { prefs.edit().putBoolean("ratio10_enabled", value).apply() }

    var maxActiveTorrents: Int
        get() = prefs.getInt("max_active_torrents", 5).coerceIn(1, 20)
        set(value) { prefs.edit().putInt("max_active_torrents", value.coerceIn(1, 20)).apply() }

    var minimumPotentialScore: Double
        get() = prefs.getFloat("minimum_potential_score", 150.0f).toDouble()
        set(value) { prefs.edit().putFloat("minimum_potential_score", value.coerceAtLeast(0.0).toFloat()).apply() }

    var targetRatio: Double
        get() = prefs.getFloat("target_ratio", 10.0f).toDouble()
        set(value) { prefs.edit().putFloat("target_ratio", value.coerceAtLeast(0.0).toFloat()).apply() }

    var deleteAfterRatio: Boolean
        get() = prefs.getBoolean("delete_after_ratio", false)
        set(value) = synchronized(lock) { prefs.edit().putBoolean("delete_after_ratio", value).apply() }

    fun setRatioPolicy(ratio: Double, deleteFiles: Boolean) = synchronized(lock) {
        prefs.edit().putFloat("target_ratio", ratio.toFloat())
            .putBoolean("delete_after_ratio", deleteFiles).apply()
    }

    /** In Ratio 10+ mode the goal is at least 10, even if an older setting was lower. */
    val effectiveTargetRatio: Double
        get() = if (ratio10Enabled) maxOf(targetRatio, 10.0) else targetRatio

    val downloadFilterConfig: DownloadFilterConfig
        get() = DownloadFilterConfig(
            enabled = autoDownloadEnabled,
            minimumSeeders = minimumSeeders,
            minimumLeecherRatio = minimumLeecherRatio,
            maximumSizeGb = maximumSizeGb,
            includeKeywords = commaSeparated(includeKeywords),
            excludeKeywords = commaSeparated(excludeKeywords),
            preferSeries = preferSeries,
            whitelistKeywords = commaSeparated(whitelistKeywords),
            favoriteKeywords = commaSeparated(favoriteKeywords),
            ratio10Enabled = ratio10Enabled,
            minimumPotentialScore = minimumPotentialScore
        )

    private fun commaSeparated(value: String): List<String> =
        value.split(",")
            .map { it.trim() }
            .filter { it.isNotEmpty() }

    /** App-specific storage needs no broad storage permission. */
    val defaultDownloadDirectory: String
        get() = java.io.File(
            appContext.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: appContext.filesDir,
            "ratiomax"
        ).absolutePath

    fun isAppSpecificDirectory(path: String): Boolean {
        val candidate = runCatching { java.io.File(path).canonicalFile }.getOrNull() ?: return false
        val roots = listOfNotNull(
            appContext.getExternalFilesDir(null),
            appContext.filesDir
        ).mapNotNull { runCatching { it.canonicalFile }.getOrNull() }
        return roots.any { candidate == it || candidate.path.startsWith(it.path + java.io.File.separator) }
    }

    var downloadDirectory: String
        get() {
            val stored = prefs.getString("download_directory", null)
            // Migrate away from public/all-files locations that required broad access.
            return if (stored != null && isAppSpecificDirectory(stored)) stored
            else defaultDownloadDirectory
        }
        set(value) {
            val safe = if (isAppSpecificDirectory(value)) value else defaultDownloadDirectory
            prefs.edit().putString("download_directory", safe).apply()
        }

    fun migrateSimulatedTorrents() = synchronized(lock) {
        if (!prefs.getBoolean("native_engine_migrated", false)) {
            val cleaned = getSavedTorrents().map {
                it.copy(
                    uploadedBytes = 0, downloadedBytes = 0, completedBytes = 0,
                    savePath = "", errorMessage = "",
                    state = com.torrent.ratiobooster.model.TorrentState.QUEUED
                )
            }
            prefs.edit().putString("saved_torrents", gson.toJson(cleaned))
                .putBoolean("native_engine_migrated", true).commit()
        }
    }

    fun updateTorrents(update: (List<TorrentItem>) -> List<TorrentItem>): List<TorrentItem> =
        synchronized(lock) {
            val result = update(getSavedTorrents())
            saveTorrents(result)
            result
        }

    fun updateTorrentsDurably(update: (List<TorrentItem>) -> List<TorrentItem>): List<TorrentItem> =
        synchronized(lock) {
            val result = update(getSavedTorrents())
            check(prefs.edit().putString("saved_torrents", gson.toJson(result)).commit()) {
                "Could not save torrent operation"
            }
            result
        }

    fun <T> withTorrentsLocked(block: (List<TorrentItem>) -> T): T =
        synchronized(lock) { block(getSavedTorrents()) }

    fun automaticallyDeletedTorrentIds(): Set<String> =
        prefs.getStringSet("auto_deleted_torrent_ids", emptySet()).orEmpty().toSet()

    fun completeTorrentDeletion(id: String) = synchronized(lock) {
        val items = getSavedTorrents()
        val item = items.find { it.id == id && it.deleteFilesRequest != null } ?: return@synchronized
        val editor = prefs.edit().putString("saved_torrents", gson.toJson(items.filterNot { it.id == id }))
        if (item.deleteFilesRequest?.startsWith("auto:") == true) {
            editor.putStringSet("auto_deleted_torrent_ids", automaticallyDeletedTorrentIds() + id)
        }
        check(editor.commit()) { "Could not save torrent removal" }
    }

    fun getSavedTorrents(): List<TorrentItem> {
        val json = prefs.getString("saved_torrents", null) ?: return emptyList()
        return try {
            val type = object : TypeToken<List<TorrentItem>>() {}.type
            gson.fromJson(json, type) ?: emptyList()
        } catch (e: Exception) {
            emptyList()
        }
    }

    fun saveTorrents(torrents: List<TorrentItem>) {
        val json = gson.toJson(torrents)
        prefs.edit().putString("saved_torrents", json).apply()
    }

    companion object {
        private val lock = Any()
    }

    init {
        migrateSimulatedTorrents()
    }
}

data class RssCheckStatus(val timestamp: Long, val successful: Boolean, val itemCount: Int)
