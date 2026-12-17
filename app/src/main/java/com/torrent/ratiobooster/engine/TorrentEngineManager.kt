package com.torrent.ratiobooster.engine

import com.torrent.ratiobooster.data.AppPreferences
import com.torrent.ratiobooster.model.TorrentItem
import com.torrent.ratiobooster.model.TorrentState
import com.torrent.ratiobooster.network.NetworkConstraintChecker
import com.torrent.ratiobooster.rss.RssFeedParser
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.InputStream

class TorrentEngineManager(
    private val preferences: AppPreferences,
    private val networkConstraintChecker: NetworkConstraintChecker,
    private val rssFeedParser: RssFeedParser = RssFeedParser()
) {
    private val _managedTorrents = MutableStateFlow<List<TorrentItem>>(preferences.getSavedTorrents())
    val managedTorrents: StateFlow<List<TorrentItem>> = _managedTorrents.asStateFlow()

    fun updateStorageLimit(limitGb: Double) {
        preferences.storageLimitGb = limitGb
    }

    fun getManagedTorrentsList(): List<TorrentItem> = preferences.getSavedTorrents()

    fun addOrUpdateTorrent(torrent: TorrentItem) {
        _managedTorrents.value = preferences.updateTorrents { items ->
            items.filterNot { it.id == torrent.id } + torrent
        }
    }

    fun removeTorrent(id: String) {
        _managedTorrents.value = preferences.updateTorrents { items -> items.filterNot { it.id == id } }
    }

    fun processIncomingCandidates(feedCandidates: List<TorrentItem>): SyncSummary {
        val wifiOnly = preferences.wifiOnly
        val isWifiOk = networkConstraintChecker.canTransferData(wifiOnly)

        if (!isWifiOk) {
            val pausedList = preferences.getSavedTorrents()
            return SyncSummary(
                wifiOk = false,
                addedCount = 0,
                prunedCount = 0,
                activeCount = pausedList.count { it.state == TorrentState.SEEDING || it.state == TorrentState.DOWNLOADING }
            )
        }

        val scoredCandidates = SmartSeriesFilter.filterAndRank(
            feedCandidates,
            preferences.downloadFilterConfig
        )

        var added = 0
        var pruned = 0
        val updatedList = preferences.updateTorrents { existing ->
            val autoDeleted = preferences.automaticallyDeletedTorrentIds()
            val result = mergeSmartIncomingTorrents(
                existing = existing,
                candidates = scoredCandidates.filterNot { it.id in autoDeleted },
                storageLimitGb = preferences.storageLimitGb,
                autoPruneEnabled = preferences.autoPruneEnabled,
                maxActiveTorrents = if (preferences.ratio10Enabled) preferences.maxActiveTorrents else Int.MAX_VALUE
            )
            added = result.addedCount
            pruned = result.prunedIds.size
            val merged = result.torrents
            merged
        }

        _managedTorrents.value = updatedList

        return SyncSummary(
            wifiOk = true,
            addedCount = added,
            prunedCount = pruned,
            activeCount = updatedList.count { it.state == TorrentState.SEEDING || it.state == TorrentState.DOWNLOADING }
        )
    }

    fun syncFromRssInputStream(inputStream: InputStream): SyncSummary {
        val candidates = rssFeedParser.parse(inputStream)
        return processIncomingCandidates(candidates)
    }
}

internal fun mergeIncomingTorrents(existing: List<TorrentItem>, candidates: List<TorrentItem>): List<TorrentItem> {
    val ids = existing.mapTo(mutableSetOf()) { it.id }
    val added = candidates.filter { ids.add(it.id) }.map {
        it.copy(
            state = TorrentState.QUEUED, uploadedBytes = 0, downloadedBytes = 0,
            completedBytes = 0, savePath = "", errorMessage = "",
            downloadBytesPerSecond = 0, uploadBytesPerSecond = 0
        )
    }
    return existing + added
}

internal fun mergeSmartIncomingTorrents(
    existing: List<TorrentItem>,
    candidates: List<TorrentItem>,
    storageLimitGb: Double,
    autoPruneEnabled: Boolean,
    maxActiveTorrents: Int = Int.MAX_VALUE
): SmartMergeResult {
    var retained = existing
    val prunedIds = mutableSetOf<String>()
    val ids = existing.mapTo(mutableSetOf()) { it.id }
    var addedCount = 0
    val storage = StorageManager(storageLimitGb)

    fun activeCount(items: List<TorrentItem>): Int = items.count {
        !it.pausedByUser && it.deleteFilesRequest == null && it.state in setOf(
            TorrentState.QUEUED, TorrentState.DOWNLOADING, TorrentState.CHECKING, TorrentState.SEEDING
        )
    }

    for (candidate in candidates) {
        if (activeCount(retained) >= maxActiveTorrents) break
        if (!ids.add(candidate.id)) continue

        val readyCandidate = candidate.copy(
            state = TorrentState.QUEUED,
            uploadedBytes = 0,
            downloadedBytes = 0,
            completedBytes = 0,
            downloadBytesPerSecond = 0,
            uploadBytesPerSecond = 0,
            savePath = "",
            errorMessage = ""
        )
        val prune = if (autoPruneEnabled) {
            storage.evaluatePruning(readyCandidate, retained) {
                it.state == TorrentState.QUEUED && it.savePath.isEmpty()
            }
        } else {
            if (storage.canFit(readyCandidate.sizeBytes, retained)) {
                PruneResult(true, emptyList(), retained, 0L)
            } else {
                PruneResult(false, emptyList(), retained, 0L)
            }
        }

        if (!prune.accepted) continue
        prune.evictedTorrents.forEach { prunedIds.add(it.id) }
        retained = prune.retainedTorrents.filterNot { it.id in prunedIds } + readyCandidate
        addedCount++
    }

    return SmartMergeResult(retained, prunedIds, addedCount)
}

data class SyncSummary(
    val wifiOk: Boolean,
    val addedCount: Int,
    val prunedCount: Int,
    val activeCount: Int
)

data class SmartMergeResult(
    val torrents: List<TorrentItem>,
    val prunedIds: Set<String>,
    val addedCount: Int
)
