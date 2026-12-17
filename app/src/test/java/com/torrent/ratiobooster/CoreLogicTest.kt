package com.torrent.ratiobooster

import com.torrent.ratiobooster.engine.DemandCalculator
import com.torrent.ratiobooster.engine.DownloadFilterConfig
import com.torrent.ratiobooster.engine.SmartSeriesFilter
import com.torrent.ratiobooster.engine.StorageManager
import com.torrent.ratiobooster.engine.mergeIncomingTorrents
import com.torrent.ratiobooster.engine.mergeSmartIncomingTorrents
import com.torrent.ratiobooster.engine.parseMagnetLink
import com.torrent.ratiobooster.model.TorrentItem
import com.torrent.ratiobooster.model.TorrentState
import com.torrent.ratiobooster.network.NetworkConstraintChecker
import com.torrent.ratiobooster.network.TrackerCookies
import com.torrent.ratiobooster.rss.RssFeedParser
import com.torrent.ratiobooster.ui.rssDisplayTitle
import com.torrent.ratiobooster.ui.formatTransferRate
import com.torrent.ratiobooster.ui.overallProgress
import com.torrent.ratiobooster.ui.parseTargetRatio
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.net.URL
import java.nio.charset.StandardCharsets

class CoreLogicTest {

    @Test
    fun ratioLimitAcceptsDecimalCommaAndRejectsInvalidValues() {
        assertEquals(1.5, parseTargetRatio("1,5")!!, 0.0001)
        assertEquals(0.0, parseTargetRatio("0")!!, 0.0001)
        assertNull(parseTargetRatio("-1"))
        assertNull(parseTargetRatio("1e100"))
        assertNull(parseTargetRatio("NaN"))
    }

    @Test
    fun magnetParsingValidatesAndNormalizesHashes() {
        val hex = "0000000000000000000000000000000000000000"
        assertEquals(hex, parseMagnetLink("magnet:?xt=urn:btih:$hex&dn=Example+file").hash)
        assertEquals("Example file", parseMagnetLink("magnet:?xt=urn:btih:$hex&dn=Example+file").title)
        assertEquals(listOf("127.0.0.1" to 6881, "::1" to 6882),
            parseMagnetLink("magnet:?xt=urn:btih:$hex&x.pe=127.0.0.1:6881&x.pe=%5B::1%5D:6882").peers)
        assertEquals(hex, parseMagnetLink("magnet:?xt=urn:btih:AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA").hash)
        val v2 = "a".repeat(64)
        assertEquals(v2, parseMagnetLink("magnet:?xt=urn:btmh:1220$v2").hash)
        assertThrows(IllegalArgumentException::class.java) { parseMagnetLink("magnet:?xt=urn:btih:notahash") }
        assertThrows(IllegalArgumentException::class.java) { parseMagnetLink("https://example.com/") }
    }

    @Test
    fun dashboardProgressWeightsVerifiedBytesAndHandlesUnknownSizes() {
        val small = TorrentItem("1", "small", "", 100, 0, 0, completedBytes = 100)
        val large = TorrentItem("2", "large", "", 900, 0, 0, completedBytes = 400)
        assertEquals(50, overallProgress(listOf(small, large)))
        assertNull(overallProgress(emptyList()))
        assertNull(overallProgress(listOf(small.copy(sizeBytes = 0))))
        assertEquals(100, overallProgress(listOf(small.copy(completedBytes = 200))))
        assertEquals(50, overallProgress(listOf(large.copy(wantedBytes = 800))))
        assertEquals(50f, large.copy(wantedBytes = 800).progressPercent, 0.001f)
    }

    @Test
    fun transferRatesUseLiveBytesPerSecondAndClearWhenInactive() {
        val torrent = TorrentItem("1", "File", "", 100, 1, 1,
            state = TorrentState.DOWNLOADING)
        val active = torrent.withTransferRates(125_000, 2_500)
        assertEquals("125.0 kB/s", formatTransferRate(active.downloadBytesPerSecond))
        assertEquals("2.5 kB/s", formatTransferRate(active.uploadBytesPerSecond))
        assertEquals("1.5 MB/s", formatTransferRate(1_500_000))
        assertEquals("0.0 kB/s", formatTransferRate(0))
        for (state in listOf(TorrentState.PAUSED, TorrentState.QUEUED, TorrentState.ERROR)) {
            val stopped = active.copy(state = state).withTransferRates(125_000, 2_500)
            assertEquals(0, stopped.downloadBytesPerSecond)
            assertEquals(0, stopped.uploadBytesPerSecond)
        }
        val seeding = active.copy(state = TorrentState.SEEDING).withTransferRates(0, 50_000)
        assertEquals(0, seeding.downloadBytesPerSecond)
        assertEquals(50_000, seeding.uploadBytesPerSecond)
        val paused = active.copy(pausedByUser = true).withTransferRates(125_000, 2_500)
        assertEquals(0, paused.uploadBytesPerSecond)
    }

    @Test
    fun rssTitleOnlyRemovesLeadingTorrentMarker() {
        assertEquals("Formula 1 Race", rssDisplayTitle("[TORRENT] Formula 1 Race"))
        assertEquals("Formula 1 Race", rssDisplayTitle("  [torrent]   Formula 1 Race"))
        assertEquals("A [TORRENT] release", rssDisplayTitle("A [TORRENT] release"))
        assertEquals("Formula 1 Race", rssDisplayTitle("Formula 1 Race"))
    }

    @Test
    fun rssDisplayUsesPublishedStatsRatherThanFallbackValues() {
        val xml = """
            <rss><channel>
                <item><title>A</title><link>https://example.com/a</link>
                    <description>(SEEDERS 12 -- LEECHERS 2)</description>
                </item>
                <item><title>B</title><link>https://example.com/b</link>
                    <size>1073741824</size>
                </item>
            </channel></rss>
        """.trimIndent()
        val items = RssFeedParser().parse(ByteArrayInputStream(xml.toByteArray()))
        assertEquals(12, items[0].feedSeeders)
        assertEquals(2, items[0].feedLeechers)
        assertNull(items[0].feedSizeBytes)
        assertNull(items[1].feedSeeders)
        assertNull(items[1].feedLeechers)
        assertEquals(1073741824L, items[1].feedSizeBytes)
    }

    @Test
    fun incomingFeedDoesNotSimulateTransfersOrReplaceExistingState() {
        val existing = TorrentItem("1", "Existing", "https://example.com/1", 100, 1, 1,
            downloadedBytes = 25, uploadedBytes = 5, completedBytes = 20, state = TorrentState.DOWNLOADING)
        val incoming = existing.copy(id = "2", downloadedBytes = 99, uploadedBytes = 99)

        val result = mergeIncomingTorrents(listOf(existing), listOf(existing, incoming, incoming))

        assertEquals(2, result.size)
        assertEquals(existing, result[0])
        assertEquals(TorrentState.QUEUED, result[1].state)
        assertEquals(0L, result[1].downloadedBytes)
        assertEquals(0L, result[1].uploadedBytes)
        assertEquals(0L, result[1].completedBytes)
    }

    @Test
    fun progressUsesVerifiedBytesRatherThanNetworkTraffic() {
        val torrent = TorrentItem("1", "File", "https://example.com/1", 100, 1, 1,
            downloadedBytes = 80, completedBytes = 25)
        assertEquals(25f, torrent.progressPercent, 0.001f)
    }

    @Test
    fun testDemandCalculator_higherLeecherToSeederRatioGivesHigherScore() {
        val now = System.currentTimeMillis()
        val highDemandScore = DemandCalculator.calculateDemandScore(seeders = 5, leechers = 200, addedTimestampMs = now, currentTimeMs = now)
        val lowDemandScore = DemandCalculator.calculateDemandScore(seeders = 100, leechers = 5, addedTimestampMs = now, currentTimeMs = now)

        assertTrue("High demand score should be strictly greater than low demand score", highDemandScore > lowDemandScore)
    }

    @Test
    fun testDemandCalculator_ageDecayReducesScore() {
        val now = System.currentTimeMillis()
        val twoDaysAgo = now - (48 * 60 * 60 * 1000L)

        val freshScore = DemandCalculator.calculateDemandScore(seeders = 10, leechers = 50, addedTimestampMs = now, currentTimeMs = now)
        val oldScore = DemandCalculator.calculateDemandScore(seeders = 10, leechers = 50, addedTimestampMs = twoDaysAgo, currentTimeMs = now)

        assertTrue("Fresh torrent should have higher demand score than old torrent", freshScore > oldScore)
    }

    @Test
    fun testStorageManager_pruningEvictsLowestDemandTorrents() {
        val manager = StorageManager(storageLimitGb = 1.0)
        val oneGbInBytes = (1024L * 1024L * 1024L)
        val halfGbInBytes = oneGbInBytes / 2

        val lowDemandTorrent = TorrentItem(
            id = "1",
            title = "Old Movie",
            downloadUrl = "http://example.com/1.torrent",
            sizeBytes = halfGbInBytes,
            seeders = 100,
            leechers = 2,
            demandScore = 10.0
        )

        val existingTorrents = listOf(lowDemandTorrent)

        val newHighDemandTorrent = TorrentItem(
            id = "2",
            title = "Popular New Release",
            downloadUrl = "http://example.com/2.torrent",
            sizeBytes = halfGbInBytes + (100 * 1024 * 1024),
            seeders = 2,
            leechers = 300,
            demandScore = 95.0
        )

        val result = manager.evaluatePruning(newHighDemandTorrent, existingTorrents)

        assertTrue("New high demand torrent should be accepted", result.accepted)
        assertEquals(1, result.evictedTorrents.size)
        assertEquals("1", result.evictedTorrents.first().id)
        assertTrue(result.retainedTorrents.isEmpty())
    }

    @Test
    fun testRssFeedParser_parsesItemsCorrectly() {
        val rssXml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <rss version="2.0">
                <channel>
                    <title>Test Tracker</title>
                    <item>
                        <title>Popular Show S01E01 [S: 20, L: 500]</title>
                        <link>https://sktorrent.eu/torrent/details.php?id=79f8d65677b3e96a56b9b7a633411f5fda3d6219</link>
                        <size>1073741824</size>
                        <seeders>20</seeders>
                        <leechers>500</leechers>
                    </item>
                </channel>
            </rss>
        """.trimIndent()

        val parser = RssFeedParser()
        val inputStream = ByteArrayInputStream(rssXml.toByteArray(Charsets.UTF_8))
        val items = parser.parse(inputStream)

        assertEquals(1, items.size)
        val item = items.first()
        assertEquals("Popular Show S01E01 [S: 20, L: 500]", item.title)
        assertEquals("https://sktorrent.eu/torrent/download.php?id=79f8d65677b3e96a56b9b7a633411f5fda3d6219", item.downloadUrl)
        assertEquals(1073741824L, item.sizeBytes)
        assertEquals(20, item.seeders)
        assertEquals(500, item.leechers)
        assertEquals(TorrentState.QUEUED, item.state)
    }

    @Test
    fun testRssFeedParser_transformSkTorrentUrl() {
        val parser = RssFeedParser()
        val detailsUrl = "https://sktorrent.eu/torrent/details.php?id=79f8d65677b3e96a56b9b7a633411f5fda3d6219"
        val downloadUrl = parser.transformToDownloadUrl(detailsUrl)
        assertEquals("https://sktorrent.eu/torrent/download.php?id=79f8d65677b3e96a56b9b7a633411f5fda3d6219", downloadUrl)
        val otherTracker = "https://example.com/torrent/details.php?id=123"
        assertEquals(otherTracker, parser.transformToDownloadUrl(otherTracker))
    }

    @Test
    fun rssRejectsExternalEntities() {
        val xml = """<?xml version="1.0"?><!DOCTYPE rss [<!ENTITY xxe SYSTEM "file:///etc/passwd">]><rss><item><title>&xxe;</title></item></rss>"""
        try {
            RssFeedParser().parse(ByteArrayInputStream(xml.toByteArray()))
            fail("RSS containing a DOCTYPE must be rejected")
        } catch (_: org.xml.sax.SAXException) {
        }
    }

    @Test
    fun rssRejectsUtf16DoctypeWithoutBom() {
        val xml = """<?xml version="1.0"?><!DOCTYPE rss [<!ENTITY xxe SYSTEM "file:///etc/passwd">]><rss><item><title>&xxe;</title></item></rss>"""
        for (charset in listOf(StandardCharsets.UTF_16LE, StandardCharsets.UTF_16BE)) {
            try {
                RssFeedParser().parse(ByteArrayInputStream(xml.toByteArray(charset)))
                fail("RSS containing a DOCTYPE must be rejected")
            } catch (_: org.xml.sax.SAXException) {
            }
        }
    }

    @Test
    fun rssItemWithEmptyEnclosureCanBeAddedWithoutDuplicatingExistingTorrent() {
        val xml = """
            <rss><channel><item>
              <title>Formula 1 Race</title>
              <link>https://example.com/race.torrent</link>
              <enclosure url="" />
            </item></channel></rss>
        """.trimIndent()
        val item = RssFeedParser().parse(ByteArrayInputStream(xml.toByteArray())).single()
        assertEquals("https://example.com/race.torrent", item.downloadUrl)

        val first = mergeIncomingTorrents(emptyList(), listOf(item))
        val existing = first.single().copy(state = TorrentState.DOWNLOADING, downloadedBytes = 42)
        val second = mergeIncomingTorrents(listOf(existing), listOf(item))
        assertEquals(listOf(existing), second)
    }

    @Test
    fun trackerCookiesUseLoginSessionOnlyForSameHttpsOrigin() {
        val feed = URL("https://sktorrent.eu/torrent/rss.php")
        val download = URL("https://sktorrent.eu:443/torrent/download.php")
        val session = "uid=example; pass=example; other=example"
        val manual = "uid=manual; pass=manual"

        assertEquals(session, TrackerCookies.select(download, feed, manual, session))
        assertEquals(manual, TrackerCookies.select(download, feed, manual, "guest=example"))
        assertEquals("", TrackerCookies.select(URL("https://other.example/file"), feed, manual, session))
        assertEquals("", TrackerCookies.select(URL("http://sktorrent.eu/file"), feed, manual, session))
        assertEquals("", TrackerCookies.select(URL("https://sktorrent.eu:8443/file"), feed, manual, session))
        assertEquals(manual, TrackerCookies.select(download, feed, manual, "uid=; pass=example"))
    }

    @Test
    fun rssParserRejectsLoginPageAsFeed() {
        val html = "<html><body>Log in</body></html>"
        try {
            RssFeedParser().parse(ByteArrayInputStream(html.toByteArray()))
            fail("HTML login page must not be accepted as RSS")
        } catch (_: IllegalArgumentException) {
        }
    }

    @Test
    fun testNetworkConstraintChecker_mockValidation() {
        val mockChecker = object : NetworkConstraintChecker {
            override fun isWifiConnected(): Boolean = false
            override fun canTransferData(wifiOnlyRequired: Boolean): Boolean = !wifiOnlyRequired
        }

        assertFalse("Should not allow transfer when wifiOnly is true and wifi is disconnected", mockChecker.canTransferData(wifiOnlyRequired = true))
        assertTrue("Should allow transfer when wifiOnly is false and internet is available", mockChecker.canTransferData(wifiOnlyRequired = false))
    }

    @Test
    fun smartSeriesFilterDetectsEpisodesAndRanksNewest() {
        val episode = SmartSeriesFilter.episodeInfo("Example.Show.S03E12.1080p")
        assertEquals(3, episode?.season)
        assertEquals(12, episode?.episode)

        val candidates = listOf(
            TorrentItem("old", "Example.Show.S03E11.1080p", "https://example.com/old", 2_000_000_000, 100, 20),
            TorrentItem("new", "Example.Show.S03E12.1080p", "https://example.com/new", 2_000_000_000, 200, 50)
        )
        val config = DownloadFilterConfig(
            enabled = true,
            minimumSeeders = 10,
            minimumLeecherRatio = 0.0,
            maximumSizeGb = 10.0,
            includeKeywords = emptyList(),
            excludeKeywords = listOf("cam"),
            preferSeries = true
        )
        val filtered = SmartSeriesFilter.filterAndRank(candidates, config)

        assertEquals("new", filtered.first().id)
    }

    @Test
    fun smartSeriesFilterRejectsExcludedAndTooSmallSeederCandidates() {
        val candidates = listOf(
            TorrentItem("excluded", "Movie.CAM.1080p", "https://example.com/a", 1_000_000_000, 100, 10),
            TorrentItem("weak", "Movie.1080p", "https://example.com/b", 1_000_000_000, 2, 100)
        )
        val config = DownloadFilterConfig(
            enabled = true,
            minimumSeeders = 10,
            minimumLeecherRatio = 0.0,
            maximumSizeGb = 10.0,
            includeKeywords = emptyList(),
            excludeKeywords = listOf("cam"),
            preferSeries = true
        )

        assertTrue(SmartSeriesFilter.filterAndRank(candidates, config).isEmpty())
    }

    @Test
    fun smartMergeAppliesStorageLimitAndEvictsLowestDemandTorrent() {
        val existing = TorrentItem(
            "low", "Old.Movie", "https://example.com/low",
            600 * 1024 * 1024, 10, 1, demandScore = 10.0
        )
        val candidate = TorrentItem(
            "high", "New.Show.S02E04.1080p", "https://example.com/high",
            600 * 1024 * 1024, 100, 50, demandScore = 95.0
        )

        val result = mergeSmartIncomingTorrents(
            existing = listOf(existing),
            candidates = listOf(candidate),
            storageLimitGb = 1.0,
            autoPruneEnabled = true
        )

        assertEquals(1, result.addedCount)
        assertEquals(setOf("low"), result.prunedIds)
        assertEquals("high", result.torrents.single().id)
    }

    @Test
    fun whitelistBypassesPeerAndIncludeRulesButNotSafetyLimits() {
        val candidate = TorrentItem(
            "f1", "Formula 1 - Race 1080p", "https://example.com/f1",
            500_000_000, 0, 0
        )
        val config = DownloadFilterConfig(
            enabled = true,
            minimumSeeders = 100,
            minimumLeecherRatio = 10.0,
            maximumSizeGb = 1.0,
            includeKeywords = listOf("different show"),
            excludeKeywords = listOf("cam"),
            preferSeries = true,
            whitelistKeywords = listOf("f1", "formula 1")
        )

        val filtered = SmartSeriesFilter.filterAndRank(listOf(candidate), config)

        assertEquals("f1", filtered.single().id)
        assertTrue(filtered.single().demandScore >= 10000.0)
        assertTrue(SmartSeriesFilter.filterAndRank(listOf(candidate.copy(sizeBytes = 2_000_000_000)), config).isEmpty())
        assertTrue(SmartSeriesFilter.filterAndRank(listOf(candidate.copy(title = "Formula 1 CAM")), config).isEmpty())
        assertTrue(SmartSeriesFilter.filterAndRank(listOf(candidate), config.copy(enabled = false)).isEmpty())
    }

    @Test
    fun whitelistMatchesWholeTokensAndReleaseSeparators() {
        assertTrue(SmartSeriesFilter.matches("F1.2026.Monaco", listOf("f1")))
        assertTrue(SmartSeriesFilter.matches("Formula.1.Monaco", listOf("formula 1")))
        assertFalse(SmartSeriesFilter.matches("F10.Monaco", listOf("f1")))
    }

    @Test
    fun smartMergeNeverEvictsStartedTorrents() {
        val started = TorrentItem(
            "started", "Started", "https://example.com/a",
            600 * 1024 * 1024, 10, 1, state = TorrentState.SEEDING,
            demandScore = 1.0, savePath = "/storage/emulated/0/Download/ratiomax"
        )
        val incoming = started.copy(id = "incoming", state = TorrentState.QUEUED, savePath = "", demandScore = 100.0)
        val result = mergeSmartIncomingTorrents(listOf(started), listOf(incoming), 1.0, true)

        assertEquals(listOf(started), result.torrents)
        assertTrue(result.prunedIds.isEmpty())
    }
}
