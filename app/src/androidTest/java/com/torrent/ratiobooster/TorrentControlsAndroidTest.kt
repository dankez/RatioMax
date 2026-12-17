package com.torrent.ratiobooster

import android.content.Intent
import android.net.Uri
import android.content.pm.PackageManager
import android.graphics.Rect
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.view.View
import android.widget.ScrollView
import androidx.core.content.ContextCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.torrent.ratiobooster.data.AppPreferences
import com.torrent.ratiobooster.engine.TorrentService
import com.torrent.ratiobooster.engine.TorrentEngineManager
import com.torrent.ratiobooster.engine.enqueueMagnet
import com.torrent.ratiobooster.model.TorrentItem
import com.torrent.ratiobooster.model.TorrentState
import com.torrent.ratiobooster.network.NetworkConstraintChecker
import com.frostwire.jlibtorrent.SessionManager
import com.frostwire.jlibtorrent.TorrentInfo
import com.frostwire.jlibtorrent.TorrentFlags
import com.frostwire.jlibtorrent.AddTorrentParams
import com.frostwire.jlibtorrent.AlertListener
import com.frostwire.jlibtorrent.alerts.Alert
import com.frostwire.jlibtorrent.alerts.SaveResumeDataAlert
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class TorrentControlsAndroidTest {
    @Test
    fun ratioLimitIsVisibleAtTopOfSettings() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        assertTrue(context.packageName.endsWith(".integrationtest"))
        instrumentation.runOnMainSync {
            val themed = ContextThemeWrapper(context, R.style.Theme_RatioBooster)
            val scroll = LayoutInflater.from(themed).inflate(R.layout.fragment_settings, null) as ScrollView
            val density = context.resources.displayMetrics.density
            val width = (320 * density).toInt()
            val height = (480 * density).toInt()
            scroll.measure(
                View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY)
            )
            scroll.layout(0, 0, width, height)
            val ratio = scroll.findViewById<View>(R.id.etTargetRatio)
            val rect = Rect()
            ratio.getDrawingRect(rect)
            scroll.offsetDescendantRectToMyCoords(ratio, rect)
            assertTrue("Ratio input must be visible without scrolling", rect.top >= 0 && rect.bottom <= height)
        }
    }

    @Test
    fun externalMagnetIntentResolvesAndQueueRejectsDuplicates() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assertTrue(context.packageName.endsWith(".integrationtest"))
        val hash = UUID.randomUUID().toString().replace("-", "") + "00000000"
        val magnet = "magnet:?xt=urn:btih:$hash&dn=Example"
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(magnet)).setPackage(context.packageName)
        val activity = context.packageManager.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)
        assertEquals(MainActivity::class.java.name, activity?.activityInfo?.name)
        val prefs = AppPreferences(context)
        prefs.saveTorrents(emptyList())
        assertTrue(enqueueMagnet(context, magnet))
        assertFalse(enqueueMagnet(context, magnet))
        assertEquals(1, prefs.getSavedTorrents().size)
    }

    @Test
    fun uploadLimitAppliesToLocalPeer() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assertTrue(context.packageName.endsWith(".integrationtest"))
        val prefs = AppPreferences(context)
        prefs.wifiOnly = false
        prefs.targetRatio = 0.0
        prefs.downloadLimitKbps = 0
        prefs.uploadLimitKbps = 8
        val runId = UUID.randomUUID().toString()
        val receivingDir = File(context.filesDir, "upload-receiver-$runId").apply { mkdirs() }
        val seedDir = File(context.filesDir, "upload-seed-$runId").apply { mkdirs() }
        val salt = runId.hashCode()
        val contents = ByteArray(131072) { ((it + salt) % 251).toByte() }
        File(seedDir, "upload.bin").writeBytes(contents)
        val metadata = ByteArrayOutputStream().apply {
            write("d4:infod6:lengthi131072e4:name10:upload.bin12:piece lengthi16384e6:pieces160:".toByteArray())
            for (offset in contents.indices step 16384) {
                write(MessageDigest.getInstance("SHA-1").digest(contents.copyOfRange(offset, offset + 16384)))
            }
            write("ee".toByteArray())
        }.toByteArray()
        val info = TorrentInfo(metadata)
        val port = ServerSocket(0).use { it.localPort }
        val receiver = SessionManager()
        val intent = Intent(context, TorrentService::class.java)
        try {
            receiver.start()
            receiver.listenInterfaces("127.0.0.1:$port")
            receiver.download(info, receivingDir)
            val handleDeadline = System.currentTimeMillis() + 30_000
            while (receiver.find(info) == null && System.currentTimeMillis() < handleDeadline) Thread.sleep(500)
            val handle = receiver.find(info) ?: error("Local receiver did not start")
            handle.unsetFlags(TorrentFlags.AUTO_MANAGED)
            handle.resume()
            val hash = info.infoHashV1().toString()
            val magnet = "magnet:?xt=urn:btih:$hash&x.pe=127.0.0.1%3A$port"
            val id = "file:$hash"
            prefs.saveTorrents(listOf(TorrentItem(id, "upload", magnet, 0, 0, 0, savePath = seedDir.absolutePath)))
            ContextCompat.startForegroundService(context, intent)
            val deadline = System.currentTimeMillis() + 90_000
            while (handle.status().allTimeDownload() == 0L && System.currentTimeMillis() < deadline) Thread.sleep(500)
            assertTrue("Receiver must receive data", handle.status().allTimeDownload() > 0)
            val started = System.currentTimeMillis()
            while (!handle.status().isSeeding && System.currentTimeMillis() < deadline) Thread.sleep(500)
            assertTrue("Receiver must complete", handle.status().isSeeding)
            assertTrue("8 kB/s upload limit should prevent an instantaneous transfer", System.currentTimeMillis() - started >= 3000)
            assertArrayEquals(contents, File(receivingDir, "upload.bin").readBytes())
        } finally {
            context.stopService(intent)
            receiver.stop()
            prefs.uploadLimitKbps = 0
        }
    }

    @Test
    fun magnetDownloadsFromLocalPeerAndHonoursDownloadLimit() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assertTrue(context.packageName.endsWith(".integrationtest"))
        val prefs = AppPreferences(context)
        prefs.wifiOnly = false
        prefs.targetRatio = 0.0
        prefs.downloadLimitKbps = 8
        val runId = UUID.randomUUID().toString()
        val sourceDir = File(context.filesDir, "magnet-source-$runId").apply { mkdirs() }
        val destDir = File(context.filesDir, "magnet-destination-$runId").apply { mkdirs() }
        val salt = runId.hashCode()
        val contents = ByteArray(131072) { ((it + salt) % 251).toByte() }
        File(sourceDir, "magnet.bin").writeBytes(contents)
        val metadata = ByteArrayOutputStream().apply {
            write("d4:infod6:lengthi131072e4:name10:magnet.bin12:piece lengthi16384e6:pieces160:".toByteArray())
            for (offset in contents.indices step 16384) {
                write(MessageDigest.getInstance("SHA-1").digest(contents.copyOfRange(offset, offset + 16384)))
            }
            write("ee".toByteArray())
        }.toByteArray()
        val info = TorrentInfo(metadata)
        val port = ServerSocket(0).use { it.localPort }
        val source = SessionManager()
        val intent = Intent(context, TorrentService::class.java)
        try {
            source.start()
            source.listenInterfaces("127.0.0.1:$port")
            source.download(info, sourceDir)
            val seedDeadline = System.currentTimeMillis() + 30_000
            while (System.currentTimeMillis() < seedDeadline) {
                val handle = source.find(info)
                if (handle != null) {
                    handle.unsetFlags(TorrentFlags.AUTO_MANAGED)
                    handle.resume()
                    if (handle.status().isSeeding) break
                }
                Thread.sleep(500)
            }
            assertTrue("Local peer must seed the test data", source.find(info)?.status()?.isSeeding == true)
            val hash = info.infoHashV1().toString()
            val magnet = "magnet:?xt=urn:btih:$hash&x.pe=127.0.0.1%3A$port"
            val id = "file:$hash"
            prefs.saveTorrents(listOf(TorrentItem(id, "magnet", magnet, 0, 0, 0, savePath = destDir.absolutePath)))
            ContextCompat.startForegroundService(context, intent)
            await(prefs) { it.downloadedBytes > 0 && it.completedBytes < contents.size.toLong() }
            val started = System.currentTimeMillis()
            await(prefs) { it.completedBytes == contents.size.toLong() }
            assertTrue("8 kB/s limit should prevent an instantaneous transfer", System.currentTimeMillis() - started >= 3000)
            assertArrayEquals(contents, File(destDir, "magnet.bin").readBytes())
        } finally {
            context.stopService(intent)
            source.stop()
            prefs.downloadLimitKbps = 0
        }
    }

    @Test
    fun recheckPausedTorrentReadsDiskAndStartStopWorks() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assertTrue("Use the isolated integration-test application", context.packageName.endsWith(".integrationtest"))
        val prefs = AppPreferences(context)
        prefs.wifiOnly = false
        prefs.targetRatio = 0.0
        val id = "test:${UUID.randomUUID()}"
        val content = "test torrent content".toByteArray()
        val directory = File(context.filesDir, "control-test").apply { mkdirs() }
        val file = File(directory, "test.bin").apply { writeBytes(content) }
        val torrent = ByteArrayOutputStream().apply {
            write("d4:infod6:lengthi${content.size}e4:name8:test.bin12:piece lengthi16384e6:pieces20:".toByteArray())
            write(MessageDigest.getInstance("SHA-1").digest(content))
            write("ee".toByteArray())
        }.toByteArray()
        val metadata = File(context.filesDir, "torrents").apply { mkdirs() }
        File(metadata, "${UUID.nameUUIDFromBytes(id.toByteArray())}.torrent").writeBytes(torrent)
        val request = UUID.randomUUID().toString()
        prefs.saveTorrents(listOf(TorrentItem(
            id, "test", "", content.size.toLong(), 0, 0,
            savePath = directory.absolutePath, pausedByUser = true,
            state = TorrentState.PAUSED, recheckRequest = request
        )))
        val intent = Intent(context, TorrentService::class.java)
        try {
            ContextCompat.startForegroundService(context, intent)
            await(prefs) { it.recheckRequest == null && it.state == TorrentState.PAUSED && it.completedBytes == content.size.toLong() }
            file.writeBytes(ByteArray(content.size))
            prefs.updateTorrents { items -> items.map { it.copy(retryRequest = UUID.randomUUID().toString()) } }
            await(prefs) { it.retryRequest == null && it.state == TorrentState.PAUSED }
            prefs.updateTorrents { items -> items.map { it.copy(recheckRequest = UUID.randomUUID().toString()) } }
            await(prefs) { it.recheckRequest == null && it.state == TorrentState.PAUSED && it.completedBytes == 0L }
            prefs.updateTorrents { items -> items.map { it.copy(pausedByUser = false, state = TorrentState.QUEUED) } }
            await(prefs) { it.state == TorrentState.DOWNLOADING }
            prefs.updateTorrents { items -> items.map { it.copy(pausedByUser = true, state = TorrentState.PAUSED) } }
            await(prefs) { it.state == TorrentState.PAUSED && it.downloadBytesPerSecond == 0 && it.uploadBytesPerSecond == 0 }

            val selectionId = "test:${UUID.randomUUID()}"
            val first = ByteArray(16384) { 1 }
            val second = ByteArray(16384) { 2 }
            val bundle = File(directory, "bundle").apply { mkdirs() }
            File(bundle, "a.bin").writeBytes(first)
            val multi = ByteArrayOutputStream().apply {
                write("d4:infod5:filesld6:lengthi16384e4:pathl5:a.bineed6:lengthi16384e4:pathl5:b.bineee4:name6:bundle12:piece lengthi16384e6:pieces40:".toByteArray())
                write(MessageDigest.getInstance("SHA-1").digest(first))
                write(MessageDigest.getInstance("SHA-1").digest(second))
                write("ee".toByteArray())
            }.toByteArray()
            File(metadata, "${UUID.nameUUIDFromBytes(selectionId.toByteArray())}.torrent").writeBytes(multi)
            prefs.saveTorrents(listOf(TorrentItem(
                selectionId, "selection", "", 32768, 0, 0,
                savePath = directory.absolutePath, excludedFiles = listOf(1)
            )))
            await(prefs) { it.wantedBytes == 16384L && it.completedBytes == 16384L }
            prefs.updateTorrents { items -> items.map { it.copy(excludedFiles = emptyList()) } }
            await(prefs) { it.wantedBytes == 32768L && it.completedBytes == 16384L && it.state == TorrentState.DOWNLOADING }
        } finally {
            context.stopService(intent)
        }
    }

    @Test
    fun removalKeepsFilesOrDeletesOnlyUnsharedTorrentFiles() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assertTrue(context.packageName.endsWith(".integrationtest"))
        val prefs = AppPreferences(context)
        prefs.wifiOnly = false
        prefs.targetRatio = 0.0
        val directory = File(context.filesDir, "remove-${UUID.randomUUID()}").apply { mkdirs() }
        val file = File(directory, "test.bin").apply { writeBytes("torrent content".toByteArray()) }
        val unrelated = File(directory, "other.bin").apply { writeText("keep") }
        val metadataDir = File(context.filesDir, "torrents").apply { mkdirs() }
        fun addMetadata(id: String, data: ByteArray) {
            val metadata = ByteArrayOutputStream().apply {
                write("d4:infod6:lengthi${data.size}e4:name8:test.bin12:piece lengthi16384e6:pieces20:".toByteArray())
                write(MessageDigest.getInstance("SHA-1").digest(data))
                write("ee".toByteArray())
            }.toByteArray()
            File(metadataDir, "${UUID.nameUUIDFromBytes(id.toByteArray())}.torrent").writeBytes(metadata)
        }
        val id = "test:${UUID.randomUUID()}"
        val sharedId = "test:${UUID.randomUUID()}"
        addMetadata(id, file.readBytes())
        addMetadata(sharedId, "different".toByteArray())
        val item = TorrentItem(id, "target", "", file.length(), 0, 0, savePath = directory.absolutePath)
        val shared = TorrentItem(sharedId, "shared", "", 9, 0, 0,
            savePath = directory.absolutePath, pausedByUser = true, state = TorrentState.PAUSED)
        val intent = Intent(context, TorrentService::class.java)
        fun waitFor(predicate: () -> Boolean) {
            val deadline = System.currentTimeMillis() + 60_000
            while (!predicate() && System.currentTimeMillis() < deadline) Thread.sleep(500)
            assertTrue("Timed out waiting for removal", predicate())
        }
        try {
            prefs.saveTorrents(listOf(item))
            ContextCompat.startForegroundService(context, intent)
            await(prefs) { it.completedBytes == file.length() }
            prefs.updateTorrents { emptyList() }
            Thread.sleep(6_000)
            assertTrue("Removing only the torrent must keep its file", file.isFile)

            prefs.saveTorrents(listOf(item, shared))
            prefs.updateTorrentsDurably { items -> items.map {
                if (it.id == id) it.copy(deleteFilesRequest = UUID.randomUUID().toString(), pausedByUser = true)
                else it
            } }
            waitFor { prefs.getSavedTorrents().any { it.id == id && it.state == TorrentState.ERROR } }
            assertTrue("Shared data must not be deleted", file.isFile)
            prefs.updateTorrentsDurably { items -> items.filterNot { it.id == sharedId }.map {
                it.copy(deleteFilesRequest = UUID.randomUUID().toString(), errorMessage = "", state = TorrentState.PAUSED)
            } }
            waitFor { prefs.getSavedTorrents().none { it.id == id } }
            assertFalse("Torrent file should be deleted", file.exists())
            assertEquals("keep", unrelated.readText())
        } finally {
            context.stopService(intent)
        }
    }

    @Test
    fun missingPiecesReportUnavailablePeers() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assertTrue(context.packageName.endsWith(".integrationtest"))
        val prefs = AppPreferences(context)
        prefs.wifiOnly = false
        prefs.targetRatio = 0.0
        val id = "test:${UUID.randomUUID()}"
        val directory = File(context.filesDir, "availability-${UUID.randomUUID()}").apply { mkdirs() }
        val first = ByteArray(16384) { 1 }
        val second = ByteArray(16384) { 2 }
        File(directory, "test.bin").writeBytes(first + ByteArray(second.size))
        val torrent = ByteArrayOutputStream().apply {
            write("d4:infod6:lengthi32768e4:name8:test.bin12:piece lengthi16384e6:pieces40:".toByteArray())
            write(MessageDigest.getInstance("SHA-1").digest(first))
            write(MessageDigest.getInstance("SHA-1").digest(second))
            write("ee".toByteArray())
        }.toByteArray()
        val metadata = File(context.filesDir, "torrents").apply { mkdirs() }
        File(metadata, "${UUID.nameUUIDFromBytes(id.toByteArray())}.torrent").writeBytes(torrent)
        prefs.saveTorrents(listOf(TorrentItem(id, "availability", "", 32768, 0, 0, savePath = directory.absolutePath)))
        val intent = Intent(context, TorrentService::class.java)
        try {
            ContextCompat.startForegroundService(context, intent)
            await(prefs) { it.completedBytes == 16384L && it.missingPieces == 1 && it.unavailablePieces == 1 }
        } finally {
            context.stopService(intent)
        }
    }

    @Test
    fun resumedUploadOnlyTorrentCanDownloadAgain() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assertTrue(context.packageName.endsWith(".integrationtest"))
        val prefs = AppPreferences(context)
        prefs.wifiOnly = false
        prefs.targetRatio = 0.0
        val id = "test:${UUID.randomUUID()}"
        val directory = File(context.filesDir, "upload-mode-${UUID.randomUUID()}").apply { mkdirs() }
        val first = ByteArray(16384) { 1 }
        val second = ByteArray(16384) { 2 }
        File(directory, "test.bin").writeBytes(first + ByteArray(second.size))
        val torrent = ByteArrayOutputStream().apply {
            write("d4:infod6:lengthi32768e4:name8:test.bin12:piece lengthi16384e6:pieces40:".toByteArray())
            write(MessageDigest.getInstance("SHA-1").digest(first))
            write(MessageDigest.getInstance("SHA-1").digest(second))
            write("ee".toByteArray())
        }.toByteArray()
        val metadataDir = File(context.filesDir, "torrents").apply { mkdirs() }
        val name = UUID.nameUUIDFromBytes(id.toByteArray()).toString()
        File(metadataDir, "$name.torrent").writeBytes(torrent)
        val saved = CountDownLatch(1)
        val session = SessionManager()
        session.addListener(object : AlertListener {
            override fun types(): IntArray? = null
            override fun alert(alert: Alert<*>) {
                if (alert is SaveResumeDataAlert) {
                    File(metadataDir, "$name.resume").writeBytes(AddTorrentParams.writeResumeData(alert.params()).bencode())
                    saved.countDown()
                }
            }
        })
        try {
            session.start()
            val info = TorrentInfo(torrent)
            session.download(info, directory)
            val deadline = System.currentTimeMillis() + 30_000
            while (session.find(info) == null && System.currentTimeMillis() < deadline) Thread.sleep(100)
            val handle = session.find(info) ?: error("Torrent not added")
            handle.unsetFlags(TorrentFlags.AUTO_MANAGED)
            handle.setFlags(TorrentFlags.UPLOAD_MODE)
            assertTrue(handle.status(true).flags().and_(TorrentFlags.UPLOAD_MODE).nonZero())
            handle.saveResumeData()
            assertTrue("Resume data must be saved", saved.await(30, TimeUnit.SECONDS))
        } finally {
            session.stop()
        }
        prefs.saveTorrents(listOf(TorrentItem(id, "resume", "", 32768, 0, 0, savePath = directory.absolutePath)))
        val intent = Intent(context, TorrentService::class.java)
        try {
            ContextCompat.startForegroundService(context, intent)
            await(prefs) { it.completedBytes == 16384L && it.uploadMode == false }
        } finally {
            context.stopService(intent)
        }
    }

    @Test
    fun rssCheckStatusHandlesFailuresOldResultsAndChangedFeed() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assertTrue(context.packageName.endsWith(".integrationtest"))
        val prefs = AppPreferences(context)
        val first = "https://example.test/first"
        val second = "https://example.test/second"
        prefs.rssFeedUrl = first
        assertNull(prefs.lastRssCheck())
        prefs.recordRssCheck(first, 10, true, 0)
        assertTrue(prefs.lastRssCheck()!!.successful)
        assertEquals(0, prefs.lastRssCheck()!!.itemCount)
        prefs.recordRssCheck(first, 20, false)
        prefs.recordRssCheck(first, 15, true, 10)
        assertFalse(prefs.lastRssCheck()!!.successful)
        prefs.rssFeedUrl = second
        assertNull(prefs.lastRssCheck())
        prefs.recordRssCheck(first, 30, true, 5)
        assertNull(prefs.lastRssCheck())
        prefs.recordRssCheck(second, 40, true, 3)
        assertEquals(3, prefs.lastRssCheck()!!.itemCount)
    }

    @Test
    fun automaticDeletionHonoursRatioProtectsSharedFilesAndSuppressesRss() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assertTrue(context.packageName.endsWith(".integrationtest"))
        val prefs = AppPreferences(context)
        prefs.wifiOnly = false
        context.getSharedPreferences("ratio_booster_prefs", android.content.Context.MODE_PRIVATE)
            .edit().remove("delete_after_ratio").commit()
        assertFalse("Automatic deletion must default to disabled", prefs.deleteAfterRatio)
        prefs.setRatioPolicy(20.0, false)
        val id = "test:${UUID.randomUUID()}"
        val sharedId = "test:${UUID.randomUUID()}"
        val directory = File(context.filesDir, "auto-delete-${UUID.randomUUID()}").apply { mkdirs() }
        val content = "test torrent content".toByteArray()
        val file = File(directory, "test.bin").apply { writeBytes(content) }
        val unrelated = File(directory, "other.bin").apply { writeText("keep") }
        val metadataDir = File(context.filesDir, "torrents").apply { mkdirs() }
        fun metadata(data: ByteArray) = ByteArrayOutputStream().apply {
            write("d4:infod6:lengthi${data.size}e4:name8:test.bin12:piece lengthi16384e6:pieces20:".toByteArray())
            write(MessageDigest.getInstance("SHA-1").digest(data))
            write("ee".toByteArray())
        }.toByteArray()
        val name = UUID.nameUUIDFromBytes(id.toByteArray()).toString()
        val torrent = metadata(content)
        File(metadataDir, "$name.torrent").writeBytes(torrent)
        File(metadataDir, "${UUID.nameUUIDFromBytes(sharedId.toByteArray())}.torrent").writeBytes(metadata("different".toByteArray()))
        val saved = CountDownLatch(1)
        val session = SessionManager()
        session.addListener(object : AlertListener {
            override fun types(): IntArray? = null
            override fun alert(alert: Alert<*>) {
                if (alert is SaveResumeDataAlert) {
                    val params = alert.params()
                    params.swig().setTotal_downloaded(1000)
                    params.swig().setTotal_uploaded(20000)
                    File(metadataDir, "$name.resume").writeBytes(AddTorrentParams.writeResumeData(params).bencode())
                    saved.countDown()
                }
            }
        })
        try {
            session.start()
            val info = TorrentInfo(torrent)
            session.download(info, directory)
            val deadline = System.currentTimeMillis() + 30_000
            while (session.find(info) == null && System.currentTimeMillis() < deadline) Thread.sleep(100)
            val handle = session.find(info) ?: error("Torrent not added")
            handle.saveResumeData()
            assertTrue(saved.await(30, TimeUnit.SECONDS))
        } finally {
            session.stop()
        }
        val item = TorrentItem(id, "test", "", content.size.toLong(), 0, 0, savePath = directory.absolutePath)
        val intent = Intent(context, TorrentService::class.java)
        try {
            prefs.saveTorrents(listOf(item))
            ContextCompat.startForegroundService(context, intent)
            await(prefs) { it.state == TorrentState.PAUSED && it.downloadedBytes == 1000L && it.uploadedBytes == 20000L }
            assertTrue("Deletion is disabled by default", file.isFile)
            prefs.updateTorrents { items -> items.map { it.copy(ignoreRatioLimit = true) } }
            prefs.setRatioPolicy(20.0, true)
            await(prefs) { it.state == TorrentState.SEEDING && it.ignoreRatioLimit }
            Thread.sleep(6_000)
            assertTrue("A manual ratio override must prevent deletion", file.isFile)
            prefs.setRatioPolicy(21.0, true)
            prefs.updateTorrents { items -> items.map { it.copy(ignoreRatioLimit = false) } }
            await(prefs) { it.state == TorrentState.SEEDING }
            assertTrue("A torrent below the limit must not be deleted", file.isFile)
            val shared = TorrentItem(sharedId, "shared", "", 9, 0, 0,
                savePath = directory.absolutePath, pausedByUser = true, state = TorrentState.PAUSED)
            prefs.updateTorrents { it + shared }
            prefs.setRatioPolicy(20.0, true)
            val sharedDeadline = System.currentTimeMillis() + 90_000
            while (prefs.getSavedTorrents().none { it.id == id && it.state == TorrentState.ERROR && it.pausedByUser } &&
                System.currentTimeMillis() < sharedDeadline) Thread.sleep(500)
            assertTrue("Shared data must block deletion", prefs.getSavedTorrents().any {
                it.id == id && it.state == TorrentState.ERROR && it.pausedByUser
            })
            assertTrue("Files shared with another torrent must not be deleted", file.isFile)
            prefs.updateTorrents { items -> items.filterNot { it.id == sharedId }.map {
                it.copy(pausedByUser = false, state = TorrentState.QUEUED, errorMessage = "")
            } }
            val deadline = System.currentTimeMillis() + 90_000
            while (prefs.getSavedTorrents().any { it.id == id } && System.currentTimeMillis() < deadline) Thread.sleep(500)
            assertFalse("The torrent should be removed after reaching the limit", prefs.getSavedTorrents().any { it.id == id })
            assertFalse("The torrent file should be deleted", file.exists())
            assertEquals("keep", unrelated.readText())
            assertTrue(id in prefs.automaticallyDeletedTorrentIds())
            val engine = TorrentEngineManager(prefs, object : NetworkConstraintChecker {
                override fun isWifiConnected() = true
                override fun canTransferData(wifiOnlyRequired: Boolean) = true
            })
            prefs.autoDownloadEnabled = true
            prefs.minimumSeeders = 0
            prefs.minimumLeecherRatio = 0.0
            prefs.includeKeywords = ""
            prefs.excludeKeywords = ""
            assertEquals(0, engine.processIncomingCandidates(listOf(item)).addedCount)
            assertTrue(prefs.getSavedTorrents().none { it.id == id })
            assertEquals(1, engine.processIncomingCandidates(listOf(item.copy(id = "test:${UUID.randomUUID()}"))).addedCount)
            engine.addOrUpdateTorrent(item)
            assertTrue(prefs.getSavedTorrents().any { it.id == id })
        } finally {
            context.stopService(intent)
            prefs.setRatioPolicy(0.0, false)
            prefs.saveTorrents(emptyList())
        }
    }

    private fun await(prefs: AppPreferences, predicate: (TorrentItem) -> Boolean) {
        val deadline = System.currentTimeMillis() + 90_000
        while (System.currentTimeMillis() < deadline) {
            val item = prefs.getSavedTorrents().single()
            if (predicate(item)) return
            if (item.state == TorrentState.ERROR) fail("Torrent error: ${item.errorMessage}")
            Thread.sleep(500)
        }
        fail("Timed out: ${prefs.getSavedTorrents().single()}")
    }
}
