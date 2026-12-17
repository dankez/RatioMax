package com.torrent.ratiobooster

import com.torrent.ratiobooster.engine.DemandCalculator
import com.torrent.ratiobooster.engine.DownloadFilterConfig
import com.torrent.ratiobooster.engine.SmartSeriesFilter
import com.torrent.ratiobooster.engine.mergeSmartIncomingTorrents
import com.torrent.ratiobooster.model.TorrentItem
import com.torrent.ratiobooster.rss.RssFeedParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream

class Ratio10Test {
    private fun torrent(id: String, seeders: Int, leechers: Int, sizeGb: Double = 2.0, freeleech: Boolean = false) =
        TorrentItem(id, "Torrent $id", "https://example.com/$id", (sizeGb * 1073741824).toLong(),
            seeders, leechers, freeleech = freeleech)

    @Test
    fun potentialFavoursLeechersFreshnessPracticalSizeAndFreeleech() {
        val now = System.currentTimeMillis()
        val strong = DemandCalculator.calculateDemandScore(5, 200, now, now, 2L * 1073741824)
        val weak = DemandCalculator.calculateDemandScore(200, 5, now, now, 2L * 1073741824)
        val huge = DemandCalculator.calculateDemandScore(5, 200, now, now, 40L * 1073741824)
        val free = DemandCalculator.calculateDemandScore(5, 200, now, now, 2L * 1073741824, freeleech = true)
        assertTrue(strong > weak)
        assertTrue(strong > huge)
        assertTrue(free > strong)
    }

    @Test
    fun ratio10FilterKeepsOnlyTopPotentialCandidates() {
        val config = DownloadFilterConfig(
            enabled = true, minimumSeeders = 1, minimumLeecherRatio = 0.0,
            maximumSizeGb = 50.0, includeKeywords = emptyList(), excludeKeywords = emptyList(),
            preferSeries = false, ratio10Enabled = true, minimumPotentialScore = 150.0
        )
        val ranked = SmartSeriesFilter.filterAndRank(
            listOf(torrent("weak", 100, 2), torrent("strong", 5, 200)), config
        )
        assertEquals(listOf("strong"), ranked.map { it.id })
    }

    @Test
    fun mergeRespectsActiveTorrentCap() {
        val candidates = (1..8).map { torrent(it.toString(), 5, 100).copy(demandScore = 1000.0 - it) }
        val result = mergeSmartIncomingTorrents(
            existing = emptyList(), candidates = candidates, storageLimitGb = 100.0,
            autoPruneEnabled = true, maxActiveTorrents = 5
        )
        assertEquals(5, result.addedCount)
        assertEquals(5, result.torrents.size)
    }

    @Test
    fun parserDetectsFreeleech() {
        val xml = """
            <rss><channel><item>
              <title>Movie [FREELEECH]</title><link>https://example.com/a</link>
              <size>1073741824</size><seeders>10</seeders><leechers>50</leechers>
            </item></channel></rss>
        """.trimIndent()
        val items = RssFeedParser().parse(ByteArrayInputStream(xml.toByteArray()))
        assertTrue(items.single().freeleech)
    }
}
