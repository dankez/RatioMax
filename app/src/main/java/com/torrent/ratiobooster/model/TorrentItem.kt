package com.torrent.ratiobooster.model

enum class TorrentState {
    QUEUED,
    DOWNLOADING,
    CHECKING,
    SEEDING,
    PAUSED,
    COMPLETED,
    ERROR
}

data class TorrentItem(
    val id: String,
    val title: String,
    val downloadUrl: String,
    val sizeBytes: Long,
    val seeders: Int,
    val leechers: Int,
    val addedTimestamp: Long = System.currentTimeMillis(),
    val uploadedBytes: Long = 0L,
    val downloadedBytes: Long = 0L,
    val state: TorrentState = TorrentState.QUEUED,
    val demandScore: Double = 0.0,
    val savePath: String = "",
    val errorMessage: String = "",
    val completedBytes: Long = 0L,
    val pausedByUser: Boolean = false,
    val feedSeeders: Int? = null,
    val feedLeechers: Int? = null,
    val feedSizeBytes: Long? = null,
    val downloadBytesPerSecond: Int = 0,
    val uploadBytesPerSecond: Int = 0,
    val recheckRequest: String? = null,
    val retryRequest: String? = null,
    val announceRequest: String? = null,
    val ignoreRatioLimit: Boolean = false,
    val excludedFiles: List<Int>? = null,
    val wantedBytes: Long? = null,
    val deleteFilesRequest: String? = null,
    val missingPieces: Int? = null,
    val unavailablePieces: Int? = null,
    val trackerResponded: Boolean? = null,
    val trackerSeeds: Int? = null,
    val knownPeers: Int? = null,
    val knownSeeds: Int? = null,
    val connectCandidates: Int? = null,
    val uploadMode: Boolean? = null,
    val usefulPeers: Int? = null,
    val chokedUsefulPeers: Int? = null,
    val diagnosticTime: Long? = null,
    val storageError: String? = null,
    val freeleech: Boolean = false
) {
    fun withTransferRates(download: Int, upload: Int): TorrentItem {
        val active = !pausedByUser && state in setOf(
            TorrentState.DOWNLOADING, TorrentState.SEEDING, TorrentState.COMPLETED
        )
        return copy(
            downloadBytesPerSecond = if (active) download.coerceAtLeast(0) else 0,
            uploadBytesPerSecond = if (active) upload.coerceAtLeast(0) else 0
        )
    }

    val ratio: Double
        get() = if (downloadedBytes > 0) uploadedBytes.toDouble() / downloadedBytes.toDouble() else if (uploadedBytes > 0) 100.0 else 0.0

    val progressPercent: Float
        get() {
            val wanted = wantedBytes ?: sizeBytes
            return if (wanted > 0) ((completedBytes.toDouble() / wanted.toDouble()) * 100).toFloat().coerceIn(0f, 100f) else 0f
        }
}
