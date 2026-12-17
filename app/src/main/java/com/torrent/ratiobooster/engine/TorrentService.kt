package com.torrent.ratiobooster.engine

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.frostwire.jlibtorrent.AddTorrentParams
import com.frostwire.jlibtorrent.AlertListener
import com.frostwire.jlibtorrent.SessionManager
import com.frostwire.jlibtorrent.TorrentInfo
import com.frostwire.jlibtorrent.TorrentFlags
import com.frostwire.jlibtorrent.TorrentHandle
import com.frostwire.jlibtorrent.TorrentStatus
import com.frostwire.jlibtorrent.SessionHandle
import com.frostwire.jlibtorrent.Priority
import com.frostwire.jlibtorrent.TcpEndpoint
import com.frostwire.jlibtorrent.Address
import com.frostwire.jlibtorrent.swig.ip_filter
import com.frostwire.jlibtorrent.swig.peer_info
import com.frostwire.jlibtorrent.alerts.Alert
import com.frostwire.jlibtorrent.alerts.SaveResumeDataAlert
import com.frostwire.jlibtorrent.alerts.TorrentCheckedAlert
import com.frostwire.jlibtorrent.alerts.TorrentDeletedAlert
import com.frostwire.jlibtorrent.alerts.TorrentDeleteFailedAlert
import com.frostwire.jlibtorrent.alerts.FileErrorAlert
import com.frostwire.jlibtorrent.swig.torrent_flags_t
import com.torrent.ratiobooster.MainActivity
import com.torrent.ratiobooster.data.AppPreferences
import com.torrent.ratiobooster.model.TorrentItem
import com.torrent.ratiobooster.model.TorrentState
import com.torrent.ratiobooster.network.AndroidNetworkConstraintChecker
import com.torrent.ratiobooster.network.TrackerCookies
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

class TorrentService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var preferences: AppPreferences
    private lateinit var checker: AndroidNetworkConstraintChecker
    private lateinit var connectivity: ConnectivityManager
    private lateinit var session: SessionManager
    private val infos = mutableMapOf<String, TorrentInfo>()
    private val resumeIds = ConcurrentHashMap<String, String>()
    private val attempts = mutableMapOf<String, Long>()
    private val checking = ConcurrentHashMap<String, String>()
    private val checked = ConcurrentHashMap<String, String>()
    private val fetchingMagnets = ConcurrentHashMap.newKeySet<String>()
    private val magnetJobs = ConcurrentHashMap<String, Job>()
    private val appliedSelections = mutableMapOf<String, List<Int>>()
    private val deleting = ConcurrentHashMap<String, String>()
    private val deletingPaths = ConcurrentHashMap<String, Set<String>>()
    private val lastDiagnostics = mutableMapOf<String, Long>()
    private val lastPeerCounts = mutableMapOf<String, Pair<Int, Int>>()
    private val uploadRecoveryAttempted = mutableSetOf<String>()
    private var appliedDownloadLimit = -1
    private var appliedUploadLimit = -1
    private var lastResumeSave = 0L
    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onLost(network: Network) = pauseIfNetworkDisallowed()
        override fun onAvailable(network: Network) {
            if (::session.isInitialized) {
                if (checker.canTransferData(preferences.wifiOnly)) session.resume()
                else session.pause()
            }
        }
        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) =
            pauseIfNetworkDisallowed()
    }

    private fun pauseIfNetworkDisallowed() {
        if (::session.isInitialized && !checker.canTransferData(preferences.wifiOnly)) session.pause()
    }

    override fun onCreate() {
        super.onCreate()
        preferences = AppPreferences(this)
        preferences.updateTorrents { items -> items.map { it.withTransferRates(0, 0) } }
        checker = AndroidNetworkConstraintChecker(this)
        connectivity = getSystemService(ConnectivityManager::class.java)
        connectivity.registerDefaultNetworkCallback(networkCallback)
        val channel = NotificationChannel(CHANNEL_ID, "Torrent transfers", NotificationManager.IMPORTANCE_LOW)
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        val intent = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this, 1, Intent(this, TorrentService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        startForeground(1, NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("RatioMax")
            .setContentText("Torrent service running")
            .setContentIntent(intent)
            .addAction(0, "Stop", stopIntent)
            .setOngoing(true)
            .build())
        scope.launch {
            try {
                session = SessionManager()
                session.addListener(object : AlertListener {
                    override fun types(): IntArray? = null

                    override fun alert(alert: Alert<*>) {
                        if (alert is SaveResumeDataAlert) {
                            val id = resumeIds[alert.handle().infoHash().toString()] ?: return
                            try {
                                val target = resumeFile(id)
                                val temporary = File(target.parentFile, "${target.name}.tmp")
                                temporary.writeBytes(AddTorrentParams.writeResumeData(alert.params()).bencode())
                                if (!temporary.renameTo(target)) temporary.delete()
                            } catch (_: Exception) {
                            }
                        } else if (alert is TorrentCheckedAlert) {
                            val id = resumeIds[alert.handle().infoHash().toString()] ?: return
                            checking[id]?.let { checked[id] = it }
                        } else if (alert is FileErrorAlert) {
                            val id = resumeIds[alert.handle().infoHash().toString()] ?: return
                            val message = alert.error().message()
                            updateItem(id) { it.copy(storageError = message) }
                        } else if (alert is TorrentDeletedAlert) {
                            val key = alert.infoHashes.best.toString()
                            val id = deleting[key] ?: return
                            try {
                                val paths = deletingPaths[key]
                                if (paths == null || paths.any { File(it).exists() }) {
                                    preferences.updateTorrentsDurably { items -> items.map {
                                        if (it.id != id) it else it.copy(
                                            deleteFilesRequest = null, pausedByUser = true, state = TorrentState.ERROR,
                                            errorMessage = "Some torrent files could not be deleted"
                                        )
                                    } }
                                } else {
                                    preferences.completeTorrentDeletion(id)
                                }
                                deleting.remove(key, id)
                                deletingPaths.remove(key)
                                resumeIds.entries.removeAll { it.value == id }
                            } catch (_: Exception) {
                                updateItem(id) { it.copy(errorMessage = "Files deleted, but removal could not be saved") }
                            }
                        } else if (alert is TorrentDeleteFailedAlert) {
                            val id = deleting.remove(alert.infoHash.toString()) ?: return
                            deletingPaths.remove(alert.infoHash.toString())
                            preferences.updateTorrentsDurably { items -> items.map {
                                if (it.id != id) it else it.copy(deleteFilesRequest = null, pausedByUser = true,
                                    state = TorrentState.ERROR, errorMessage = "Could not delete all torrent files")
                            } }
                        }
                    }
                })
                session.start()
                val classFilter = ip_filter()
                try {
                    // Assign LAN and internet peers to the global bandwidth class.
                    classFilter.add_rule(Address("0.0.0.0").swig(), Address("255.255.255.255").swig(), 1)
                    classFilter.add_rule(Address("::").swig(), Address("ffff:ffff:ffff:ffff:ffff:ffff:ffff:ffff").swig(), 1)
                    session.swig().set_peer_class_filter(classFilter)
                } finally {
                    classFilter.delete()
                }
                while (isActive) {
                    syncTorrents()
                    delay(5_000)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: LinkageError) {
                preferences.updateTorrents { items ->
                    items.map { it.copy(state = TorrentState.ERROR, errorMessage = "Torrent engine could not load") }
                }
                stopSelf()
            } catch (e: Exception) {
                preferences.updateTorrents { items ->
                    items.map { it.copy(state = TorrentState.ERROR, errorMessage = e.message ?: "Torrent service failed") }
                }
                stopSelf()
            } finally {
                withContext(NonCancellable) { magnetJobs.values.toList().joinAll() }
                if (::session.isInitialized) session.stop()
            }
        }
    }

    private fun syncTorrents() {
        val downloadLimit = preferences.downloadLimitKbps * 1000
        val uploadLimit = preferences.uploadLimitKbps * 1000
        if (downloadLimit != appliedDownloadLimit) {
            session.downloadRateLimit(downloadLimit)
            appliedDownloadLimit = downloadLimit
        }
        if (uploadLimit != appliedUploadLimit) {
            session.uploadRateLimit(uploadLimit)
            appliedUploadLimit = uploadLimit
        }
        val allowed = checker.canTransferData(preferences.wifiOnly)
        if (!allowed) {
            session.pause()
            preferences.updateTorrents { items ->
                items.map {
                    if (it.state == TorrentState.DOWNLOADING || it.state == TorrentState.SEEDING)
                        it.copy(state = TorrentState.PAUSED).withTransferRates(0, 0)
                    else it.withTransferRates(0, 0)
                }
            }
        }
        if (allowed) session.resume()
        val items = preferences.getSavedTorrents()
        val activeIds = items.mapTo(mutableSetOf()) { it.id }
        for (id in infos.keys.toList().filterNot { it in activeIds }) {
            val info = infos.remove(id) ?: continue
            session.find(info)?.let { session.remove(it) }
            resumeIds.entries.removeAll { it.value == id }
            checking.remove(id)
            checked.remove(id)
            appliedSelections.remove(id)
        }
        var startedMetadata = false
        val filter = preferences.downloadFilterConfig
        val orderedItems = items.sortedWith(
            compareByDescending<TorrentItem> { SmartSeriesFilter.matches(it.title, filter.whitelistKeywords) }
                .thenByDescending { SmartSeriesFilter.matches(it.title, filter.favoriteKeywords) }
                .thenByDescending { it.demandScore }
        )
        val allowedActiveIds: Set<String> = if (preferences.ratio10Enabled) {
            orderedItems.filter {
                !it.pausedByUser && it.deleteFilesRequest == null && it.recheckRequest == null &&
                    it.state != TorrentState.ERROR && it.state != TorrentState.COMPLETED
            }.take(preferences.maxActiveTorrents).mapTo(mutableSetOf()) { it.id }
        } else {
            orderedItems.mapTo(mutableSetOf()) { it.id }
        }
        for (item in orderedItems) {
            if (!checker.canTransferData(preferences.wifiOnly) && item.deleteFilesRequest == null) {
                session.pause()
                continue
            }
            try {
                if (item.deleteFilesRequest != null && magnetJobs.containsKey(item.id)) {
                    magnetJobs[item.id]?.cancel()
                    continue
                }
                if (item.retryRequest != null) {
                    magnetJobs[item.id]?.cancel()
                    val old = infos.remove(item.id)
                    if (old != null) session.find(old)?.let { session.remove(it) }
                    resumeIds.entries.removeAll { it.value == item.id }
                    checking.remove(item.id)
                    checked.remove(item.id)
                    appliedSelections.remove(item.id)
                    attempts.remove(item.id)
                    uploadRecoveryAttempted.remove(item.id)
                    updateItem(item.id) {
                        if (it.retryRequest == item.retryRequest) it.copy(retryRequest = null, storageError = null) else it
                    }
                    if (old != null) continue
                }
                var info = infos[item.id]
                if (info == null && item.id !in allowedActiveIds &&
                    item.deleteFilesRequest == null && item.recheckRequest == null) {
                    continue
                }
                if (info == null) {
                    if (deleting.isNotEmpty()) continue
                    if (item.pausedByUser && item.recheckRequest == null && item.deleteFilesRequest == null) continue
                    if (startedMetadata) continue
                    val now = System.currentTimeMillis()
                    val torrentFile = metadataFile(item.id)
                    if (item.deleteFilesRequest != null && !torrentFile.isFile) {
                        error("Cannot delete files without torrent metadata")
                    }
                    if (!torrentFile.isFile && now - (attempts[item.id] ?: 0) < RETRY_INTERVAL_MS) continue
                    startedMetadata = true
                    attempts[item.id] = now
                    if (!torrentFile.isFile && item.downloadUrl.startsWith("magnet:?", ignoreCase = true)) {
                        fetchMagnet(item, torrentFile)
                        continue
                    }
                    if (!torrentFile.isFile) downloadMetadata(item, torrentFile)
                    val latest = preferences.getSavedTorrents().find { it.id == item.id } ?: continue
                    if (latest.pausedByUser && latest.recheckRequest == null && latest.deleteFilesRequest == null) continue
                    info = TorrentInfo(torrentFile)
                    val savePath = item.savePath.ifBlank { preferences.downloadDirectory }
                    val directory = File(savePath)
                    if (!directory.exists() && !directory.mkdirs()) error("Cannot create download directory")
                    if (!directory.isDirectory || !directory.canWrite()) error("Download directory is not writable")
                    val root = directory.canonicalFile
                    val files = info.files()
                    for (index in 0 until files.numFiles()) {
                        val file = File(root, files.filePath(index)).canonicalFile
                        require(file.path.startsWith(root.path + "/")) { "Invalid torrent file path" }
                    }
                    val used = preferences.getSavedTorrents().filter { it.id != item.id && it.savePath.isNotEmpty() }
                        .sumOf { it.sizeBytes }
                    val limit = (preferences.storageLimitGb * 1024 * 1024 * 1024).toLong()
                    if (info.totalSize() > limit - used) error("Storage limit exceeded")
                    val key = info.infoHashV1()?.toString() ?: info.infoHashV2()?.toString()?.take(40)
                        ?: error("Torrent has no info hash")
                    require(resumeIds[key] == null || resumeIds[key] == item.id) { "Torrent already added" }
                    resumeIds[key] = item.id
                    updateItem(item.id) {
                        it.copy(sizeBytes = info.totalSize(), savePath = directory.absolutePath, errorMessage = "")
                    }
                    infos[item.id] = info
                    val peers = if (item.downloadUrl.startsWith("magnet:?", true)) {
                        parseMagnetLink(item.downloadUrl).peers.mapNotNull { (host, port) ->
                            try { TcpEndpoint(host, port) } catch (_: IllegalArgumentException) { null }
                        }
                    } else null
                    session.download(info, directory, resumeFile(item.id), null, peers, TorrentFlags.PAUSED)
                }
                val handle = session.find(info) ?: continue
                if (!handle.isValid) continue
                val latest = preferences.getSavedTorrents().find { it.id == item.id } ?: continue
                if (latest.deleteFilesRequest != null) {
                    val key = info.infoHashV2()?.toString()?.take(40) ?: info.infoHashV1()?.toString()
                        ?: error("Torrent has no info hash")
                    if (deleting.containsKey(key)) continue
                    preferences.withTorrentsLocked { current ->
                        val target = current.find { it.id == item.id && it.deleteFilesRequest == latest.deleteFilesRequest }
                            ?: return@withTorrentsLocked
                        deletingPaths[key] = validateDeleteFiles(target, info, current)
                        deleting[key] = item.id
                        session.remove(handle, SessionHandle.DELETE_FILES)
                    }
                    infos.remove(item.id)
                    continue
                }
                val excluded = latest.excludedFiles
                if (excluded != null && appliedSelections[item.id] != excluded) {
                    require(excluded.all { it in 0 until info.numFiles() }) { "Invalid file selection" }
                    val skipped = excluded.toSet()
                    handle.prioritizeFiles(Array(info.numFiles()) { index ->
                        if (index in skipped) Priority.IGNORE else Priority.NORMAL
                    })
                    appliedSelections[item.id] = excluded.toList()
                }
                val completedRequest = checked.remove(item.id)
                if (completedRequest != null && checking.remove(item.id, completedRequest)) {
                    updateItem(item.id) {
                        if (it.recheckRequest == completedRequest) it.copy(recheckRequest = null) else it
                    }
                    handle.saveResumeData()
                }
                val request = latest.recheckRequest
                if (request != null && request != completedRequest && !checking.containsKey(item.id)) {
                    checking[item.id] = request
                    try {
                        handle.unsetFlags(TorrentFlags.AUTO_MANAGED)
                        handle.forceRecheck()
                        handle.resume()
                    } catch (e: Exception) {
                        checking.remove(item.id, request)
                        throw e
                    }
                }
                val status = handle.status()
                var missing: Int? = null
                var unavailable: Int? = null
                var useful: Int? = null
                var chokedUseful: Int? = null
                var sampledAt: Long? = null
                val peerCounts = status.numPeers() to status.numSeeds()
                if (!status.isFinished && status.downloadPayloadRate() == 0 &&
                    (peerCounts != lastPeerCounts[item.id] ||
                        System.currentTimeMillis() - (lastDiagnostics[item.id] ?: 0L) >= 30_000)) {
                    try {
                        val pieces = handle.status(TorrentHandle.QUERY_PIECES).pieces()
                        val availability = handle.pieceAvailability()
                        if (pieces.size() == availability.size && availability.isNotEmpty()) {
                            missing = (availability.indices).count { !pieces.getBit(it) }
                            unavailable = (availability.indices).count { !pieces.getBit(it) && availability[it] == 0 }
                        }
                        val interested = peer_info.interesting.to_int()
                        val remoteChoked = peer_info.remote_choked.to_int()
                        val peers = handle.peerInfo().filter { it.flags() and interested != 0 }
                        useful = peers.size
                        chokedUseful = peers.count { it.flags() and remoteChoked != 0 }
                        sampledAt = System.currentTimeMillis()
                    } catch (_: Exception) {
                        // Diagnostics must not interrupt transfers.
                    }
                    lastDiagnostics[item.id] = System.currentTimeMillis()
                    lastPeerCounts[item.id] = peerCounts
                }
                val paused = status.flags().and_(TorrentFlags.PAUSED).nonZero()
                val error = status.errorCode()
                if (status.flags().and_(TorrentFlags.UPLOAD_MODE).nonZero() &&
                    !latest.pausedByUser && !status.isFinished && error.value() == 0 &&
                    uploadRecoveryAttempted.add(item.id)) {
                    handle.unsetFlags(TorrentFlags.UPLOAD_MODE)
                    handle.saveResumeData()
                }
                val downloaded = status.allTimeDownload()
                val uploaded = status.allTimeUpload()
                val targetReached = !latest.ignoreRatioLimit && downloaded > 0 &&
                    preferences.effectiveTargetRatio > 0 &&
                    uploaded.toDouble() / downloaded.toDouble() >= preferences.effectiveTargetRatio &&
                    status.isFinished
                if (targetReached && status.isSeeding && status.state() == TorrentStatus.State.SEEDING && error.value() == 0 &&
                    !latest.pausedByUser && !checking.containsKey(item.id) && preferences.deleteAfterRatio) {
                    var queued = false
                    preferences.updateTorrentsDurably { current ->
                        current.map {
                            val ratioLimit = preferences.effectiveTargetRatio
                            if (it.id == item.id && it.deleteFilesRequest == null && it.recheckRequest == null &&
                                it.retryRequest == null && !it.pausedByUser && !it.ignoreRatioLimit &&
                                preferences.deleteAfterRatio && ratioLimit > 0 &&
                                downloaded > 0 && uploaded.toDouble() / downloaded.toDouble() >= ratioLimit) {
                                queued = true
                                it.copy(deleteFilesRequest = "auto:${UUID.randomUUID()}", pausedByUser = true,
                                    state = TorrentState.PAUSED, errorMessage = "").withTransferRates(0, 0)
                            } else it
                        }
                    }
                    if (queued) {
                        handle.unsetFlags(TorrentFlags.AUTO_MANAGED)
                        handle.pause()
                        continue
                    }
                }
                if (latest.announceRequest != null && !latest.pausedByUser && !targetReached &&
                    !paused && error.value() == 0) {
                    handle.forceReannounce()
                    updateItem(item.id) {
                        if (it.announceRequest == latest.announceRequest) it.copy(announceRequest = null) else it
                    }
                }
                if ((latest.pausedByUser || item.id !in allowedActiveIds) &&
                    latest.deleteFilesRequest == null && !checking.containsKey(item.id)) {
                    handle.unsetFlags(TorrentFlags.AUTO_MANAGED)
                    if (!paused) handle.pause()
                } else if (paused && error.value() == 0 && (!targetReached || checking.containsKey(item.id))) {
                    handle.unsetFlags(TorrentFlags.AUTO_MANAGED)
                    handle.resume()
                }
                if (targetReached && !paused && !checking.containsKey(item.id)) {
                    handle.unsetFlags(TorrentFlags.AUTO_MANAGED)
                    handle.pause()
                }
                updateItem(item.id) {
                    it.copy(
                        downloadedBytes = status.allTimeDownload(),
                        uploadedBytes = status.allTimeUpload(),
                        completedBytes = status.totalWantedDone(),
                        wantedBytes = status.totalWanted(),
                        seeders = status.numSeeds(),
                        leechers = (status.numPeers() - status.numSeeds()).coerceAtLeast(0),
                        missingPieces = if (status.downloadPayloadRate() > 0 || status.isFinished) null else missing ?: it.missingPieces,
                        unavailablePieces = if (status.downloadPayloadRate() > 0 || status.isFinished) null else unavailable ?: it.unavailablePieces,
                        trackerResponded = status.currentTracker().isNotEmpty(),
                        trackerSeeds = status.numComplete().takeIf { count -> count >= 0 },
                        knownPeers = status.listPeers(),
                        knownSeeds = status.listSeeds(),
                        connectCandidates = status.connectCandidates(),
                        uploadMode = status.flags().and_(TorrentFlags.UPLOAD_MODE).nonZero(),
                        usefulPeers = if (status.downloadPayloadRate() > 0 || status.isFinished) null else useful ?: it.usefulPeers,
                        chokedUsefulPeers = if (status.downloadPayloadRate() > 0 || status.isFinished) null else chokedUseful ?: it.chokedUsefulPeers,
                        diagnosticTime = if (status.downloadPayloadRate() > 0 || status.isFinished) null else sampledAt ?: it.diagnosticTime,
                        state = when {
                            error.value() != 0 -> TorrentState.ERROR
                            checking.containsKey(item.id) -> TorrentState.CHECKING
                            it.pausedByUser -> TorrentState.PAUSED
                            targetReached -> TorrentState.PAUSED
                            status.isSeeding -> TorrentState.SEEDING
                            status.isFinished -> TorrentState.COMPLETED
                            else -> TorrentState.DOWNLOADING
                        },
                        errorMessage = if (error.value() != 0) error.message() else ""
                    ).withTransferRates(status.downloadPayloadRate(), status.uploadPayloadRate())
                }
                if (System.currentTimeMillis() - lastResumeSave > 30_000) handle.saveResumeData()
            } catch (e: Exception) {
                if (item.deleteFilesRequest != null) {
                    deleting.entries.filter { it.value == item.id }.forEach {
                        deleting.remove(it.key, item.id)
                        deletingPaths.remove(it.key)
                    }
                }
                updateItem(item.id) {
                    it.copy(state = TorrentState.ERROR, errorMessage = e.message ?: "Torrent failed",
                        deleteFilesRequest = null, pausedByUser = it.pausedByUser || it.deleteFilesRequest != null)
                        .withTransferRates(0, 0)
                }
            }
        }
        if (System.currentTimeMillis() - lastResumeSave > 30_000) lastResumeSave = System.currentTimeMillis()
    }

    private fun updateItem(id: String, update: (TorrentItem) -> TorrentItem) {
        preferences.updateTorrents { items -> items.map { if (it.id == id) update(it) else it } }
    }

    private fun validateDeleteFiles(target: TorrentItem, info: TorrentInfo, items: List<TorrentItem>): Set<String> {
        require(target.savePath.isNotBlank()) { "Download location is unknown" }
        fun paths(item: TorrentItem, metadata: TorrentInfo): Set<String> {
            val root = File(item.savePath.ifBlank { preferences.downloadDirectory }).canonicalFile
            val files = metadata.files()
            return (0 until files.numFiles()).map { index ->
                val file = File(root, files.filePath(index)).absoluteFile.normalize()
                require(file.path.startsWith(root.path + "/") && file == file.canonicalFile) {
                    "Unsafe torrent file path"
                }
                file.path
            }.toSet()
        }
        val targetPaths = paths(target, info)
        for (other in items.filter { it.id != target.id }) {
            val otherRoot = File(other.savePath.ifBlank { preferences.downloadDirectory }).canonicalFile
            if (targetPaths.none { it.startsWith(otherRoot.path + "/") }) continue
            val otherFile = metadataFile(other.id)
            require(otherFile.isFile) { "Cannot verify whether another torrent shares these files" }
            val otherPaths = paths(other, infos[other.id] ?: TorrentInfo(otherFile))
            require(targetPaths.intersect(otherPaths).isEmpty()) { "Files are shared with another torrent" }
        }
        return targetPaths
    }

    private fun metadataFile(id: String): File = File(metadataDirectory(), "${safeId(id)}.torrent")
    private fun resumeFile(id: String): File = File(metadataDirectory(), "${safeId(id)}.resume")
    private fun safeId(id: String): String = UUID.nameUUIDFromBytes(id.toByteArray()).toString()
    private fun metadataDirectory(): File = File(filesDir, "torrents").also { it.mkdirs() }

    private fun fetchMagnet(item: TorrentItem, target: File) {
        if (!fetchingMagnets.add(item.id)) return
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val link = parseMagnetLink(item.downloadUrl)
                val bytes = runInterruptible { session.fetchMagnet(item.downloadUrl, 60, cacheDir) }
                    ?: error("Magnet metadata unavailable")
                require(bytes.size <= MAX_METADATA_BYTES) { "Torrent metadata is too large" }
                val info = TorrentInfo(bytes)
                require(info.isValid) { "Invalid magnet metadata" }
                val hashes = listOfNotNull(info.infoHashV1()?.toString(), info.infoHashV2()?.toString())
                require(hashes.any { it.equals(link.hash, true) }) { "Magnet metadata hash mismatch" }
                if (!isActive || preferences.getSavedTorrents().none {
                        it.id == item.id && it.downloadUrl == item.downloadUrl
                    }) return@launch
                val temporary = File(target.parentFile, "${target.name}.tmp")
                temporary.writeBytes(bytes)
                check(temporary.renameTo(target)) { "Cannot save torrent metadata" }
                updateItem(item.id) { it.copy(title = info.name(), sizeBytes = info.totalSize(), errorMessage = "") }
            } catch (e: Exception) {
                if (isActive) updateItem(item.id) {
                    it.copy(state = TorrentState.ERROR, errorMessage = "Magnet metadata unavailable; retry later")
                }
            } finally {
                fetchingMagnets.remove(item.id)
            }
        }
        magnetJobs[item.id] = job
        job.invokeOnCompletion { magnetJobs.remove(item.id, job) }
        job.start()
    }

    private fun downloadMetadata(item: TorrentItem, target: File) {
        var url = URL(item.downloadUrl)
        repeat(5) {
            require(url.protocol == "https" || url.protocol == "http") { "Unsupported torrent URL" }
            val network = connectivity.activeNetwork ?: error("No network")
            if (preferences.wifiOnly) {
                val capabilities = connectivity.getNetworkCapabilities(network)
                require(capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true) { "Wi-Fi required" }
            }
            val connection = network.openConnection(url) as HttpURLConnection
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 10_000
            connection.readTimeout = 20_000
            val cookie = TrackerCookies.forUrl(url, preferences)
            if (cookie.isNotEmpty()) {
                connection.setRequestProperty("Cookie", cookie)
            }
            try {
                val code = connection.responseCode
                if (code in 300..399) {
                    val location = connection.getHeaderField("Location") ?: error("Invalid redirect")
                    val next = URL(url, location)
                    require(url.protocol != "https" || next.protocol == "https") { "Insecure redirect" }
                    url = next
                } else {
                    require(code in 200..299) { "Torrent download returned HTTP $code" }
                    val bytes = connection.inputStream.use { input ->
                        val output = java.io.ByteArrayOutputStream()
                        val buffer = ByteArray(8192)
                        while (true) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            require(output.size() + count <= MAX_METADATA_BYTES) { "Torrent metadata is too large" }
                            output.write(buffer, 0, count)
                        }
                        output.toByteArray()
                    }
                    TorrentInfo(bytes)
                    val temporary = File(target.parentFile, "${target.name}.tmp")
                    temporary.writeBytes(bytes)
                    check(temporary.renameTo(target)) { "Cannot save torrent metadata" }
                    return
                }
            } finally {
                connection.disconnect()
            }
        }
        error("Too many redirects")
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    override fun onDestroy() {
        connectivity.unregisterNetworkCallback(networkCallback)
        scope.cancel()
        preferences.updateTorrents { items ->
            items.map {
                if (it.state == TorrentState.DOWNLOADING || it.state == TorrentState.SEEDING)
                    it.copy(state = TorrentState.PAUSED).withTransferRates(0, 0)
                else it.withTransferRates(0, 0)
            }
        }
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL_ID = "torrent_transfers"
        private const val ACTION_STOP = "com.torrent.ratiobooster.STOP"
        private const val MAX_METADATA_BYTES = 10 * 1024 * 1024
        private const val RETRY_INTERVAL_MS = 60_000L
    }
}
