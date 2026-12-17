package com.torrent.ratiobooster.ui

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.fragment.app.Fragment
import com.torrent.ratiobooster.data.AppPreferences
import com.torrent.ratiobooster.databinding.FragmentDashboardBinding
import com.torrent.ratiobooster.model.TorrentItem
import com.torrent.ratiobooster.network.AndroidNetworkConstraintChecker
import java.util.Locale

class DashboardFragment : Fragment() {
    private var _binding: FragmentDashboardBinding? = null
    private val binding get() = _binding!!
    private val handler = Handler(Looper.getMainLooper())
    private val refresh = object : Runnable {
        override fun run() {
            if (_binding != null) {
                updateUi()
                handler.postDelayed(this, 5_000)
            }
        }
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = FragmentDashboardBinding.inflate(inflater, container, false)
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

    fun updateUi() {
        val context = context ?: return
        val prefs = AppPreferences(context)
        val torrents = prefs.getSavedTorrents()
        val uploaded = torrents.sumOf { it.uploadedBytes }
        val downloaded = torrents.sumOf { it.downloadedBytes }
        val ratio = if (downloaded > 0) uploaded.toDouble() / downloaded else if (uploaded > 0) 100.0 else 0.0
        binding.tvGlobalRatio.text = String.format(Locale.US, "%.2f", ratio)
        binding.tvUploaded.text = String.format(Locale.US, "Uploaded: %.1f MB", uploaded / 1048576.0)
        binding.tvDownloaded.text = String.format(Locale.US, "Downloaded: %.1f MB", downloaded / 1048576.0)
        val usedGb = torrents.sumOf { it.sizeBytes }.toDouble() / 1073741824.0
        val limit = prefs.storageLimitGb
        binding.pbStorage.progress = if (limit > 0) (usedGb / limit * 100).toInt().coerceIn(0, 100) else 0
        binding.tvStorageStatus.text = String.format(Locale.US, "%.2f GB / %.1f GB Used", usedGb, limit)
        val checker = AndroidNetworkConstraintChecker(context)
        val wifiText = when {
            checker.isWifiConnected() -> "Wi-Fi Status: Connected (Active)"
            prefs.wifiOnly -> "Wi-Fi Status: Not Connected (Transfers Paused)"
            else -> "Wi-Fi Status: Not Connected"
        }
        val active = torrents.count {
            !it.pausedByUser && it.state.name in setOf("QUEUED", "DOWNLOADING", "CHECKING", "SEEDING")
        }
        val top = torrents.maxByOrNull { it.demandScore }
        val ratio10Text = if (prefs.ratio10Enabled) {
            val topText = top?.let {
                " • top potenciál ${String.format(Locale.US, "%.0f", it.demandScore)}" +
                    if (it.freeleech) " (freeleech)" else ""
            } ?: ""
            "\nRatio 10+: zapnuté • aktívnych $active/${prefs.maxActiveTorrents} • cieľ ${String.format(Locale.US, "%.1f", prefs.effectiveTargetRatio)}$topText"
        } else "\nRatio 10+: vypnuté"
        binding.tvWifiStatus.text = wifiText + ratio10Text
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}

internal fun overallProgress(torrents: List<TorrentItem>): Int? {
    val sized = torrents.filter { (it.wantedBytes ?: it.sizeBytes) > 0 }
    if (sized.isEmpty()) return null
    val total = sized.sumOf { (it.wantedBytes ?: it.sizeBytes).toDouble() }
    val completed = sized.sumOf { it.completedBytes.coerceIn(0, it.wantedBytes ?: it.sizeBytes).toDouble() }
    return (completed / total * 100).toInt().coerceIn(0, 100)
}
