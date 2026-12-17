package com.torrent.ratiobooster.engine

import com.torrent.ratiobooster.model.TorrentItem
import kotlin.math.max

data class DownloadFilterConfig(
    val enabled: Boolean,
    val minimumSeeders: Int,
    val minimumLeecherRatio: Double,
    val maximumSizeGb: Double,
    val includeKeywords: List<String>,
    val excludeKeywords: List<String>,
    val preferSeries: Boolean,
    val whitelistKeywords: List<String> = emptyList(),
    val favoriteKeywords: List<String> = emptyList(),
    val ratio10Enabled: Boolean = false,
    val minimumPotentialScore: Double = 0.0
)

data class EpisodeInfo(
    val season: Int,
    val episode: Int
) {
    val sortKey: Int
        get() = season * 1000 + episode
}

object SmartSeriesFilter {

    private val episodePattern = Regex(
        """(?i)(?:s(?:eason)?[\s._-]*(\d{1,2})[\s._-]*(?:e(?:p(?:isode)?|pisode)?[\s._-]*)(\d{1,3})|(\d{1,2})x(\d{1,3}))"""
    )

    fun episodeInfo(title: String): EpisodeInfo? {
        val match = episodePattern.find(title) ?: return null
        val season = match.groupValues[1].ifBlank { match.groupValues[3] }.toIntOrNull()
        val episode = match.groupValues[2].ifBlank { match.groupValues[4] }.toIntOrNull()
        return if (season != null && episode != null) EpisodeInfo(season, episode) else null
    }

    fun filterAndRank(
        candidates: List<TorrentItem>,
        config: DownloadFilterConfig,
        currentTimeMs: Long = System.currentTimeMillis()
    ): List<TorrentItem> {
        if (!config.enabled) return emptyList()

        val include = config.includeKeywords.filter { it.isNotBlank() }
        val exclude = config.excludeKeywords.filter { it.isNotBlank() }
        val whitelist = config.whitelistKeywords.filter { it.isNotBlank() }
        val favorites = config.favoriteKeywords.filter { it.isNotBlank() }
        val maxSizeBytes = config.maximumSizeGb * 1024.0 * 1024.0 * 1024.0

        return candidates
            .filter { torrent ->
                val leecherRatio = torrent.leechers.toDouble() / max(1, torrent.seeders).toDouble()
                val includesMatch = include.isEmpty() || matches(torrent.title, include)
                val excludedMatch = matches(torrent.title, exclude)
                val whitelisted = matches(torrent.title, whitelist)

                !excludedMatch && torrent.sizeBytes.toDouble() <= maxSizeBytes &&
                    (whitelisted || (torrent.seeders >= config.minimumSeeders &&
                        leecherRatio >= config.minimumLeecherRatio && includesMatch))
            }
            .map { torrent ->
                val demand = DemandCalculator.updateTorrentDemand(torrent, currentTimeMs)
                demand.copy(
                    demandScore = rankingScore(
                        torrent = demand,
                        preferSeries = config.preferSeries,
                        whitelisted = matches(demand.title, whitelist),
                        favorite = matches(demand.title, favorites)
                    )
                )
            }
            .filter { torrent ->
                !config.ratio10Enabled || torrent.freeleech ||
                    (torrent.leechers > 0 && torrent.demandScore >= config.minimumPotentialScore)
            }
            .sortedWith(
                compareByDescending<TorrentItem> { if (config.ratio10Enabled) it.demandScore else 0.0 }
                    .thenByDescending { matches(it.title, whitelist) }
                    .thenByDescending { matches(it.title, favorites) }
                    .thenByDescending { it.demandScore }
                    .thenByDescending { episodeInfo(it.title)?.sortKey ?: 0 }
                    .thenByDescending { it.seeders }
            )
    }

    fun rankingScore(
        torrent: TorrentItem,
        preferSeries: Boolean,
        whitelisted: Boolean = false,
        favorite: Boolean = false
    ): Double {
        val demandScore = torrent.demandScore
        val episode = episodeInfo(torrent.title)
        val episodeBonus = if (preferSeries && episode != null) {
            (episode.sortKey.coerceAtMost(100000).toDouble() / 1000000.0) * 150.0
        } else 0.0
        val qualityBonus = qualityBonus(torrent.title)
        val priorityBonus = if (whitelisted) 10000.0 else if (favorite) 500.0 else 0.0
        return ((demandScore * 0.82) + (episodeBonus * 0.12) + (qualityBonus * 0.06) + priorityBonus)
            .let { (it * 100.0).let { rounded -> kotlin.math.round(rounded) / 100.0 } }
    }

    private fun qualityBonus(title: String): Double {
        val lower = title.lowercase()
        return when {
            "2160p" in lower || "4k" in lower -> 40.0
            "1080p" in lower -> 30.0
            "720p" in lower -> 20.0
            "proper" in lower || "repack" in lower -> 10.0
            else -> 5.0
        }
    }

    private fun normalize(value: String): String =
        value.lowercase().replace(Regex("[^\\p{L}\\p{N}]+"), " ").trim()

    fun matches(title: String, keywords: List<String>): Boolean {
        val normalizedTitle = " ${normalize(title)} "
        return keywords.any { keyword ->
            val normalizedKeyword = normalize(keyword)
            normalizedKeyword.isNotEmpty() && normalizedTitle.contains(" $normalizedKeyword ")
        }
    }
}
