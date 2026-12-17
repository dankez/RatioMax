package com.torrent.ratiobooster.ui

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.os.Environment
import android.provider.DocumentsContract
import android.webkit.CookieManager
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.Fragment
import androidx.activity.result.contract.ActivityResultContracts
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import com.torrent.ratiobooster.data.AppPreferences
import com.torrent.ratiobooster.databinding.FragmentSettingsBinding
import com.torrent.ratiobooster.network.TrackerCookies
import com.torrent.ratiobooster.worker.RatioBoosterWorker
import java.io.File

class SettingsFragment : Fragment() {

    private var _binding: FragmentSettingsBinding? = null
    private val binding get() = _binding!!
    private val directoryPicker = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val uri = result.data?.data
        if (result.resultCode == Activity.RESULT_OK && uri != null && _binding != null) {
            try {
                require(uri.authority == "com.android.externalstorage.documents")
                val parts = DocumentsContract.getTreeDocumentId(uri).split(":", limit = 2)
                val volume = parts[0]
                val root = if (volume.equals("primary", true)) Environment.getExternalStorageDirectory()
                    else File("/storage", volume)
                val path = File(root, parts.getOrElse(1) { "" }).canonicalFile
                require(path.path == root.canonicalPath || path.path.startsWith(root.canonicalPath + "/"))
                binding.etDownloadDirectory.setText(path.path)
            } catch (_: Exception) {
                Toast.makeText(requireContext(), "Choose a directory on device storage", Toast.LENGTH_LONG).show()
            }
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentSettingsBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        val prefs = AppPreferences(requireContext())

        binding.etStorageLimit.setText(prefs.storageLimitGb.toString())
        binding.etDownloadDirectory.setText(prefs.downloadDirectory)
        binding.etRssFeed.setText(prefs.rssFeedUrl)
        binding.etTrackerUid.setText(prefs.trackerUid)
        binding.etTrackerPass.setText(prefs.trackerPass)
        binding.switchWifiOnly.isChecked = prefs.wifiOnly
        binding.etDownloadLimit.setText(prefs.downloadLimitKbps.toString())
        binding.etUploadLimit.setText(prefs.uploadLimitKbps.toString())
        binding.switchAutoPrune.isChecked = prefs.autoPruneEnabled
        binding.switchAutoDownload.isChecked = prefs.autoDownloadEnabled
        binding.etMinimumSeeders.setText(prefs.minimumSeeders.toString())
        binding.etMinimumLeecherRatio.setText(prefs.minimumLeecherRatio.toString())
        binding.etMaximumSize.setText(prefs.maximumSizeGb.toString())
        binding.etIncludeKeywords.setText(prefs.includeKeywords)
        binding.etExcludeKeywords.setText(prefs.excludeKeywords)
        binding.etWhitelistKeywords.setText(prefs.whitelistKeywords)
        binding.etFavoriteKeywords.setText(prefs.favoriteKeywords)
        binding.switchPreferSeries.isChecked = prefs.preferSeries
        binding.etTargetRatio.setText(prefs.targetRatio.toString())
        binding.switchDeleteAfterRatio.isChecked = prefs.deleteAfterRatio
        var deletionConfirmed = false
        binding.switchDeleteAfterRatio.setOnCheckedChangeListener { _, checked ->
            if (checked && !prefs.deleteAfterRatio && !deletionConfirmed) {
                binding.switchDeleteAfterRatio.isChecked = false
                AlertDialog.Builder(requireContext())
                    .setTitle("Enable automatic deletion?")
                    .setMessage("After saving, completed torrents that reach the ratio limit will be permanently removed along with their files. This can happen immediately for torrents already at the limit.")
                    .setPositiveButton("Enable") { _, _ ->
                        if (_binding != null) {
                            deletionConfirmed = true
                            binding.switchDeleteAfterRatio.isChecked = true
                        }
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
        }
        binding.btnTrackerLogin.setOnClickListener {
            startActivity(Intent(requireContext(), TrackerLoginActivity::class.java))
        }
        binding.btnChooseDirectory.setOnClickListener {
            directoryPicker.launch(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE))
        }
        binding.btnSyncRss.setOnClickListener {
            val request = OneTimeWorkRequestBuilder<RatioBoosterWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
            WorkManager.getInstance(requireContext()).enqueueUniqueWork(
                "RatioBoosterManualRssSync", ExistingWorkPolicy.KEEP, request
            )
            Toast.makeText(requireContext(), "RSS check scheduled using saved settings", Toast.LENGTH_LONG).show()
        }

        binding.btnSave.setOnClickListener {
            val limitStr = binding.etStorageLimit.text.toString()
            val limitGb = limitStr.toDoubleOrNull()
            if (limitGb == null || !limitGb.isFinite() || limitGb <= 0) {
                Toast.makeText(requireContext(), "Storage limit must be greater than zero", Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }
            val directory = File(binding.etDownloadDirectory.text.toString().trim())
            if (!directory.isAbsolute || !prefs.isAppSpecificDirectory(directory.canonicalPath)) {
                Toast.makeText(requireContext(), "Downloads must stay in app-specific storage", Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }

            val minimumSeeders = binding.etMinimumSeeders.text.toString().toIntOrNull()
            val minimumLeecherRatio = binding.etMinimumLeecherRatio.text.toString().toDoubleOrNull()
            val maximumSize = binding.etMaximumSize.text.toString().toDoubleOrNull()
            val targetRatio = parseTargetRatio(binding.etTargetRatio.text.toString())
            val downloadLimit = binding.etDownloadLimit.text.toString().toIntOrNull()
            val uploadLimit = binding.etUploadLimit.text.toString().toIntOrNull()
            if (downloadLimit == null || uploadLimit == null ||
                downloadLimit !in 0..2_147_483 || uploadLimit !in 0..2_147_483) {
                Toast.makeText(requireContext(), "Speed limits must be 0–2147483 kB/s", Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }
            if (minimumSeeders == null || minimumSeeders < 0) {
                Toast.makeText(requireContext(), "Minimum seeders must be zero or greater", Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }
            if (minimumLeecherRatio == null || !minimumLeecherRatio.isFinite() || minimumLeecherRatio < 0) {
                Toast.makeText(requireContext(), "Leecher ratio must be zero or greater", Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }
            if (maximumSize == null || !maximumSize.isFinite() || maximumSize <= 0) {
                Toast.makeText(requireContext(), "Maximum torrent size must be greater than zero", Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }

            if (targetRatio == null) {
                Toast.makeText(requireContext(), "Target ratio must be zero or greater", Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }
            val deleteAfterRatio = binding.switchDeleteAfterRatio.isChecked
            if (deleteAfterRatio && targetRatio == 0.0) {
                Toast.makeText(requireContext(), "Set a ratio limit above zero to enable automatic deletion", Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }

            prefs.storageLimitGb = limitGb
            prefs.downloadDirectory = directory.canonicalPath
            prefs.rssFeedUrl = binding.etRssFeed.text.toString().trim()
            prefs.trackerUid = binding.etTrackerUid.text.toString().trim()
            prefs.trackerPass = binding.etTrackerPass.text.toString().trim()
            prefs.wifiOnly = binding.switchWifiOnly.isChecked
            prefs.downloadLimitKbps = downloadLimit
            prefs.uploadLimitKbps = uploadLimit
            prefs.autoPruneEnabled = binding.switchAutoPrune.isChecked
            prefs.autoDownloadEnabled = binding.switchAutoDownload.isChecked
            prefs.minimumSeeders = minimumSeeders
            prefs.minimumLeecherRatio = minimumLeecherRatio
            prefs.maximumSizeGb = maximumSize
            prefs.includeKeywords = binding.etIncludeKeywords.text.toString()
            prefs.excludeKeywords = binding.etExcludeKeywords.text.toString()
            prefs.whitelistKeywords = binding.etWhitelistKeywords.text.toString()
            prefs.favoriteKeywords = binding.etFavoriteKeywords.text.toString()
            prefs.preferSeries = binding.switchPreferSeries.isChecked
            prefs.setRatioPolicy(targetRatio, deleteAfterRatio)

            Toast.makeText(requireContext(), "Settings Saved", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onResume() {
        super.onResume()
        val cookies = CookieManager.getInstance().getCookie("https://sktorrent.eu/torrent/rss.php").orEmpty()
        binding.tvTrackerSession.text = if (TrackerCookies.hasSession(cookies)) {
            "SKTorrent session detected. UID and pass below are only for manual setup."
        } else {
            "SKTorrent session not detected. Sign in, or enter UID and pass manually."
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}

internal fun parseTargetRatio(value: String): Double? =
    value.trim().replace(',', '.').toDoubleOrNull()
        ?.takeIf { it.isFinite() && it >= 0 && it <= Float.MAX_VALUE.toDouble() }
