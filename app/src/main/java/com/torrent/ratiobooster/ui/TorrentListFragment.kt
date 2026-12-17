package com.torrent.ratiobooster.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.DocumentsContract
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.webkit.MimeTypeMap
import android.widget.Toast
import android.widget.EditText
import android.widget.PopupMenu
import android.text.InputType
import androidx.appcompat.app.AlertDialog
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.FileProvider
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.frostwire.jlibtorrent.TorrentInfo
import com.torrent.ratiobooster.data.AppPreferences
import com.torrent.ratiobooster.databinding.FragmentTorrentListBinding
import com.torrent.ratiobooster.engine.TorrentEngineManager
import com.torrent.ratiobooster.engine.TorrentService
import com.torrent.ratiobooster.engine.parseMagnetLink
import com.torrent.ratiobooster.engine.enqueueMagnet
import com.torrent.ratiobooster.network.AndroidNetworkConstraintChecker
import com.torrent.ratiobooster.model.TorrentItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

class TorrentListFragment : Fragment() {

    private var _binding: FragmentTorrentListBinding? = null
    private val binding get() = _binding!!
    private val adapter = TorrentListAdapter(::showDetails, ::manageTorrent, ::toggleTorrent, ::requestRecheck)
    private var detailsDialog: AlertDialog? = null
    private var detailsTorrentId: String? = null
    private val torrentPicker = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) importTorrent(uri)
    }
    private val handler = Handler(Looper.getMainLooper())
    private val refresh = object : Runnable {
        override fun run() {
            if (_binding != null) {
                updateList()
                handler.postDelayed(this, 5_000)
            }
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentTorrentListBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onResume() {
        super.onResume()
        handler.post(refresh)
    }

    override fun onPause() {
        handler.removeCallbacks(refresh)
        super.onPause()
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        binding.rvTorrents.layoutManager = LinearLayoutManager(requireContext())
        binding.rvTorrents.adapter = adapter
        binding.btnAddTorrent.setOnClickListener { button ->
            PopupMenu(requireContext(), button).apply {
                menu.add("Torrent file").setOnMenuItemClickListener { torrentPicker.launch("*/*"); true }
                menu.add("Magnet link").setOnMenuItemClickListener { showAddMagnet(); true }
                show()
            }
        }
        binding.btnRemoveAllTorrents.setOnClickListener {
            AlertDialog.Builder(requireContext())
                .setMessage("Remove all torrents, including errors? Downloaded files will remain. RSS may add new torrents.")
                .setPositiveButton("Remove all") { _, _ ->
                    AppPreferences(requireContext()).updateTorrents { items -> items.filter { it.deleteFilesRequest != null } }
                    updateList()
                }
                .setNegativeButton("Cancel", null)
                .show()
        }
        updateList()
    }

    private fun showAddMagnet() {
        val input = EditText(requireContext()).apply {
            hint = "magnet:?xt=..."
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        }
        val dialog = AlertDialog.Builder(requireContext())
            .setTitle("Add magnet link")
            .setView(input)
            .setPositiveButton("Add", null)
            .setNegativeButton("Cancel", null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val value = input.text.toString().trim()
                try {
                    parseMagnetLink(value)
                } catch (_: Exception) {
                    input.error = "Invalid magnet link"
                    return@setOnClickListener
                }
                val added = enqueueMagnet(requireContext(), value)
                if (added) {
                    startEngine()
                    dialog.dismiss()
                    updateList()
                } else {
                    input.error = "Torrent already in list"
                }
            }
        }
        dialog.show()
    }

    private fun importTorrent(uri: Uri) {
        val context = requireContext().applicationContext
        viewLifecycleOwner.lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val bytes = context.contentResolver.openInputStream(uri)?.use { input ->
                        val output = java.io.ByteArrayOutputStream()
                        val buffer = ByteArray(8192)
                        while (true) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            require(output.size() + count <= 10 * 1024 * 1024) { "Torrent metadata is too large" }
                            output.write(buffer, 0, count)
                        }
                        output.toByteArray()
                    } ?: error("Cannot open torrent file")
                    val info = TorrentInfo(bytes)
                    require(info.isValid) { "Invalid torrent file" }
                    val hash = info.infoHashV1()?.toString() ?: info.infoHashV2()?.toString()
                        ?: error("Torrent has no info hash")
                    val id = "file:$hash"
                    val safeId = UUID.nameUUIDFromBytes(id.toByteArray()).toString()
                    val directory = File(context.filesDir, "torrents")
                    check(directory.isDirectory || directory.mkdirs()) { "Cannot create metadata directory" }
                    val target = File(directory, "$safeId.torrent")
                    val temporary = File(directory, "$safeId.tmp")
                    temporary.writeBytes(bytes)
                    check(temporary.renameTo(target)) { "Cannot save torrent file" }
                    AppPreferences(context).updateTorrents { items ->
                        if (items.any { it.id == id }) items else items + TorrentItem(
                            id = id, title = info.name(), downloadUrl = "", sizeBytes = info.totalSize(),
                            seeders = 0, leechers = 0
                        )
                    }
                }
            }
            if (result.isFailure) {
                Toast.makeText(requireContext(), result.exceptionOrNull()?.message ?: "Cannot add torrent", Toast.LENGTH_LONG).show()
            } else {
                updateList()
            }
        }
    }

    private fun showDetails(torrent: TorrentItem) {
        detailsTorrentId = torrent.id
        detailsDialog = AlertDialog.Builder(requireContext())
            .setTitle(torrent.title)
            .setMessage(detailMessage(torrent))
            .setPositiveButton("Files") { _, _ -> showFiles(torrent) }
            .setNeutralButton("Open directory") { _, _ -> openDirectory(torrent) }
            .setNegativeButton("Manage") { _, _ -> manageTorrent(torrent) }
            .setOnDismissListener {
                detailsDialog = null
                detailsTorrentId = null
            }
            .show()
    }

    private fun detailMessage(torrent: TorrentItem): String {
        val location = torrent.savePath.ifBlank { "Not assigned yet" }
        val error = if (torrent.errorMessage.isNotEmpty()) "\nError: ${torrent.errorMessage}" else ""
        val storage = if (torrent.uploadMode == true)
            "\nDownload stopped by storage error. Retry after checking disk space and permissions." +
                (torrent.storageError?.let { "\nStorage: $it" } ?: "") else ""
        val download = getString(com.torrent.ratiobooster.R.string.torrent_download_speed,
            formatTransferRate(torrent.downloadBytesPerSecond))
        val upload = getString(com.torrent.ratiobooster.R.string.torrent_upload_speed,
            formatTransferRate(torrent.uploadBytesPerSecond))
        val availability = if (torrent.missingPieces != null && torrent.unavailablePieces != null) {
            val sampled = torrent.diagnosticTime?.let {
                java.text.DateFormat.getTimeInstance(java.text.DateFormat.MEDIUM).format(java.util.Date(it))
            } ?: "—"
            "\nMissing pieces: ${torrent.missingPieces} (unavailable from connected peers: ${torrent.unavailablePieces}, $sampled)"
        } else ""
        val tracker = if (torrent.trackerResponded == true) "\nTracker: responded" else ""
        val peers = if (torrent.knownPeers != null && torrent.knownSeeds != null)
            "\nKnown peers: ${torrent.knownPeers} (seeds: ${torrent.knownSeeds})" else ""
        return "State: ${torrent.state}\nLocation: $location\nProgress: ${torrent.progressPercent.toInt()}%\n$download\n$upload$availability$tracker$peers$storage$error"
    }

    private fun manageTorrent(torrent: TorrentItem) {
        if (torrent.deleteFilesRequest != null) {
            Toast.makeText(requireContext(), "Deleting torrent files", Toast.LENGTH_SHORT).show()
            return
        }
        val action = if (torrent.pausedByUser || torrent.state == com.torrent.ratiobooster.model.TorrentState.PAUSED) "Start" else "Stop"
        AlertDialog.Builder(requireContext())
            .setTitle(torrent.title)
            .setItems(arrayOf(action, "Recheck files", "Select files", "Retry", "Reannounce to tracker", "Remove torrent")) { _, which ->
                when (which) {
                    0 -> toggleTorrent(torrent)
                    1 -> requestRecheck(torrent)
                    2 -> selectFiles(torrent)
                    3 -> retryTorrent(torrent)
                    4 -> reannounceTorrent(torrent)
                    5 -> showRemoveOptions(torrent)
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showRemoveOptions(torrent: TorrentItem) {
        AlertDialog.Builder(requireContext())
            .setTitle("Remove torrent")
            .setItems(arrayOf("Only torrent (keep files)", "Torrent and files")) { _, which ->
                if (which == 0) {
                    AppPreferences(requireContext()).updateTorrents { items -> items.filterNot { it.id == torrent.id } }
                    updateList()
                } else {
                    AlertDialog.Builder(requireContext())
                        .setTitle("Delete downloaded files?")
                        .setMessage("This permanently deletes the torrent's files. Files shared with another torrent are protected.")
                        .setPositiveButton("Delete files") { _, _ ->
                            try {
                                AppPreferences(requireContext()).updateTorrentsDurably { items ->
                                    items.map {
                                        if (it.id == torrent.id) it.copy(
                                            deleteFilesRequest = UUID.randomUUID().toString(),
                                            pausedByUser = true, errorMessage = ""
                                        ) else it
                                    }
                                }
                                startEngine()
                                updateList()
                            } catch (_: Exception) {
                                Toast.makeText(requireContext(), "Could not queue file deletion", Toast.LENGTH_LONG).show()
                            }
                        }
                        .setNegativeButton("Cancel", null)
                        .show()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun toggleTorrent(torrent: TorrentItem) {
        val prefs = AppPreferences(requireContext())
        prefs.updateTorrents { items ->
            items.map {
                if (it.id != torrent.id) it else {
                    val paused = !(it.pausedByUser || it.state == com.torrent.ratiobooster.model.TorrentState.PAUSED)
                    it.copy(
                        pausedByUser = paused,
                        ignoreRatioLimit = !paused && it.downloadedBytes > 0 &&
                            (it.wantedBytes ?: it.sizeBytes) > 0 && it.completedBytes >= (it.wantedBytes ?: it.sizeBytes) &&
                            prefs.effectiveTargetRatio > 0 && it.ratio >= prefs.effectiveTargetRatio,
                        downloadBytesPerSecond = 0,
                        uploadBytesPerSecond = 0,
                        state = if (paused) com.torrent.ratiobooster.model.TorrentState.PAUSED
                        else com.torrent.ratiobooster.model.TorrentState.QUEUED
                    )
                }
            }
        }
        if (torrent.pausedByUser || torrent.state == com.torrent.ratiobooster.model.TorrentState.PAUSED) startEngine()
        updateList()
    }

    private fun retryTorrent(torrent: TorrentItem) {
        AppPreferences(requireContext()).updateTorrents { items ->
            items.map {
                if (it.id == torrent.id) it.copy(
                    retryRequest = UUID.randomUUID().toString(), errorMessage = "",
                    state = if (it.pausedByUser) com.torrent.ratiobooster.model.TorrentState.PAUSED
                    else com.torrent.ratiobooster.model.TorrentState.QUEUED
                ) else it
            }

        }
        startEngine()
        Toast.makeText(requireContext(), "Retry queued", Toast.LENGTH_SHORT).show()
        updateList()
    }

    private fun reannounceTorrent(torrent: TorrentItem) {
        AppPreferences(requireContext()).updateTorrents { items ->
            items.map {
                if (it.id == torrent.id) it.copy(announceRequest = UUID.randomUUID().toString()) else it
            }
        }
        startEngine()
        Toast.makeText(requireContext(), "Tracker announce queued until active", Toast.LENGTH_SHORT).show()
        updateList()
    }

    private fun requestRecheck(torrent: TorrentItem) {
        AppPreferences(requireContext()).updateTorrents { items ->
            items.map {
                if (it.id == torrent.id && it.recheckRequest == null)
                    it.copy(recheckRequest = UUID.randomUUID().toString()) else it
            }
        }
        startEngine()
        Toast.makeText(requireContext(), "Recheck queued", Toast.LENGTH_SHORT).show()
        updateList()
    }

    private fun startEngine() {
        ContextCompat.startForegroundService(requireContext(), Intent(requireContext(), TorrentService::class.java))
    }

    private fun selectFiles(torrent: TorrentItem) {
        val current = AppPreferences(requireContext()).getSavedTorrents().find { it.id == torrent.id } ?: return
        if (current.state == com.torrent.ratiobooster.model.TorrentState.SEEDING) {
            Toast.makeText(requireContext(), "File selection is unavailable for completed torrents", Toast.LENGTH_LONG).show()
            return
        }
        try {
            val id = UUID.nameUUIDFromBytes(current.id.toByteArray()).toString()
            val info = TorrentInfo(File(requireContext().filesDir, "torrents/$id.torrent"))
            val files = info.files()
            val paths = (0 until files.numFiles()).map { files.filePath(it) }
            val excluded = current.excludedFiles.orEmpty().toSet()
            val selected = BooleanArray(paths.size) { it !in excluded }
            val dialog = AlertDialog.Builder(requireContext())
                .setTitle("Files to download")
                .setMultiChoiceItems(paths.toTypedArray(), selected) { _, index, checked -> selected[index] = checked }
                .setPositiveButton("Save", null)
                .setNegativeButton("Cancel", null)
                .create()
            dialog.setOnShowListener {
                dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                    if (selected.none { it }) {
                        Toast.makeText(requireContext(), "Select at least one file", Toast.LENGTH_SHORT).show()
                    } else {
                        val skipped = selected.indices.filterNot { selected[it] }
                        AppPreferences(requireContext()).updateTorrents { items ->
                            items.map { if (it.id == current.id) it.copy(excludedFiles = skipped) else it }
                        }
                        startEngine()
                        dialog.dismiss()
                        updateList()
                    }
                }
            }
            dialog.show()
        } catch (_: Exception) {
            Toast.makeText(requireContext(), "Torrent files are not available yet", Toast.LENGTH_LONG).show()
        }
    }

    private fun showFiles(torrent: TorrentItem) {
        try {
            val id = UUID.nameUUIDFromBytes(torrent.id.toByteArray()).toString()
            val info = TorrentInfo(File(requireContext().filesDir, "torrents/$id.torrent"))
            val files = info.files()
            val paths = (0 until files.numFiles()).map { files.filePath(it) }
            AlertDialog.Builder(requireContext())
                .setTitle("Files")
                .setItems(paths.toTypedArray()) { _, index -> openFile(torrent, paths[index]) }
                .setNegativeButton("Close", null)
                .show()
        } catch (_: Exception) {
            Toast.makeText(requireContext(), "Torrent files are not available yet", Toast.LENGTH_LONG).show()
        }
    }

    private fun openFile(torrent: TorrentItem, relativePath: String) {
        try {
            val directory = File(torrent.savePath).canonicalFile
            val file = File(directory, relativePath).canonicalFile
            require(torrent.savePath.isNotEmpty() && file.path.startsWith(directory.path + "/") && file.isFile)
            val uri = FileProvider.getUriForFile(requireContext(), "${requireContext().packageName}.files", file)
            val extension = file.extension.lowercase()
            val type = MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension) ?: "application/octet-stream"
            val intent = Intent(Intent.ACTION_VIEW).setDataAndType(uri, type)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            if (type.startsWith("video/")) {
                try {
                    startActivity(Intent(intent).setPackage("org.videolan.vlc"))
                    return
                } catch (_: ActivityNotFoundException) {
                }
            }
            startActivity(Intent.createChooser(intent, "Open file"))
        } catch (_: Exception) {
            Toast.makeText(requireContext(), "File is not available or no app can open it", Toast.LENGTH_LONG).show()
        }
    }

    private fun openDirectory(torrent: TorrentItem) {
        val path = torrent.savePath
        val root = Environment.getExternalStorageDirectory().path
        if (path.isEmpty() || (path != root && !path.startsWith("$root/"))) {
            Toast.makeText(requireContext(), "Directory is not available in the system file browser", Toast.LENGTH_LONG).show()
            return
        }
        try {
            val relative = path.removePrefix(root).trimStart('/')
            val uri = DocumentsContract.buildDocumentUri("com.android.externalstorage.documents", "primary:$relative")
            val intent = Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, DocumentsContract.Document.MIME_TYPE_DIR)
            startActivity(intent)
        } catch (_: Exception) {
            try {
                val uri = DocumentsContract.buildDocumentUri(
                    "com.android.externalstorage.documents",
                    "primary:${path.removePrefix(root).trimStart('/')}"
                )
                startActivity(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).putExtra(DocumentsContract.EXTRA_INITIAL_URI, uri))
            } catch (_: Exception) {
                Toast.makeText(requireContext(), "No file manager can open this directory", Toast.LENGTH_LONG).show()
            }
        }
    }

    fun updateList() {
        val context = context ?: return
        val prefs = AppPreferences(context)
        val networkChecker = AndroidNetworkConstraintChecker(context)
        val engineManager = TorrentEngineManager(prefs, networkChecker)

        val torrents = engineManager.getManagedTorrentsList()
        adapter.submitList(torrents)
        if (detailsDialog != null) {
            val torrent = torrents.find { it.id == detailsTorrentId }
            if (torrent != null) detailsDialog?.setMessage(detailMessage(torrent))
            else detailsDialog?.dismiss()
        }

        if (torrents.isEmpty()) {
            binding.tvEmptyState.visibility = View.VISIBLE
            binding.rvTorrents.visibility = View.GONE
        } else {
            binding.tvEmptyState.visibility = View.GONE
            binding.rvTorrents.visibility = View.VISIBLE
        }
    }

    override fun onDestroyView() {
        detailsDialog?.dismiss()
        super.onDestroyView()
        _binding = null
    }
}
