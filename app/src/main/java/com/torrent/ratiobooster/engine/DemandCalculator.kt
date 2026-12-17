package com.torrent.ratiobooster.engine

import com.torrent.ratiobooster.model.TorrentItem
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min

/**
 * Ratio 10+ potential score.
 *
 * Higher is better. The score favours many leechers per seeder, a large
 * absolute leecher pool, fresh torrents, a practical size for a phone
 * (roughly 0.3-6 GB) and freeleech releases, where download does not
 * hurt the tracker ratio.
 */
object DemandCalculator {

    fun calculateDemandScore(
        seeders: Int,
        leechers: Int,
        addedTimestampMs: Long,
        currentTimeMs: Long = System.currentTimeMillis(),
        sizeBytes: Long = 0L,
        freeleech: Boolean = false
    ): Double {
        val safeSeeders = max(1, seeders)
        val safeLeechers = max(0, leechers)
        if (safeLeechers == 0) return if (freeleech) 1.0 else 0.0

        val leecherRatio = min(20.0, safeLeechers.toDouble() / safeSeeders.toDouble())
        val leecherVolumeWeight = ln(safeLeechers + 1.0) * 3.0
        val seederHealth = min(1.0, safeSeeders / 20.0) * 2.0

        val ageHours = max(0.0, (currentTimeMs - addedTimestampMs).toDouble() / 3_600_000.0)
        val freshnessFactor = 0.25 + 0.75 * exp(-ageHours / 36.0)

        val sizeGb = sizeBytes.toDouble() / 1_073_741_824.0
        val sizeFactor = when {
            sizeBytes <= 0L -> 0.85
            sizeGb < 0.1 -> 0.55
            sizeGb < 0.3 -> 0.8
            sizeGb <= 6.0 -> 1.0
            sizeGb <= 12.0 -> 0.8
            sizeGb <= 25.0 -> 0.6
            else -> 0.4
        }
        val freeleechFactor = if (freeleech) 1.8 else 1.0
        val rawScore = (leecherRatio * 10.0 + leecherVolumeWeight + seederHealth) *
            freshnessFactor * sizeFactor * freeleechFactor
        return (rawScore * 100.0).roundToTwoDecimals()
    }

    fun updateTorrentDemand(torrent: TorrentItem, currentTimeMs: Long = System.currentTimeMillis()): TorrentItem {
        val score = calculateDemandScore(
            seeders = torrent.seeders,
            leechers = torrent.leechers,
            addedTimestampMs = torrent.addedTimestamp,
            currentTimeMs = currentTimeMs,
            sizeBytes = torrent.sizeBytes,
            freeleech = torrent.freeleech
        )
        return torrent.copy(demandScore = score)
    }

    private fun Double.roundToTwoDecimals(): Double {
        return (this * 100.0).let { Math.round(it) / 100.0 }
    }
}
