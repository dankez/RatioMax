package com.torrent.ratiobooster.worker

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.torrent.ratiobooster.data.AppPreferences
import com.torrent.ratiobooster.engine.TorrentEngineManager
import com.torrent.ratiobooster.network.AndroidNetworkConstraintChecker
import com.torrent.ratiobooster.rss.RssFeedFetcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext

class RatioBoosterWorker(
    context: Context,
    workerParams: WorkerParameters
) : CoroutineWorker(context, workerParams) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val preferences = AppPreferences(applicationContext)
        val networkChecker = AndroidNetworkConstraintChecker(applicationContext)
        val engineManager = TorrentEngineManager(preferences, networkChecker)

        val feedUrl = preferences.rssFeedUrl
        if (feedUrl.isBlank()) {
            return@withContext Result.success()
        }
        val startedAt = System.currentTimeMillis()
        if (!networkChecker.canTransferData(preferences.wifiOnly)) {
            preferences.recordRssCheck(feedUrl, startedAt, false)
            return@withContext Result.retry()
        }

        var fetched = false
        try {
            val candidates = RssFeedFetcher(applicationContext).fetch(preferences, feedUrl)
            preferences.recordRssCheck(feedUrl, startedAt, true, candidates.size)
            fetched = true
            engineManager.processIncomingCandidates(candidates)
            Result.success()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!fetched) preferences.recordRssCheck(feedUrl, startedAt, false)
            Result.retry()
        }
    }
}
