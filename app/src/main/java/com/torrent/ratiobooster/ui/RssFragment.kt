package com.torrent.ratiobooster.ui

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.widget.doAfterTextChanged
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.torrent.ratiobooster.data.AppPreferences
import com.torrent.ratiobooster.databinding.FragmentRssBinding
import com.torrent.ratiobooster.databinding.ItemRssBinding
import com.torrent.ratiobooster.engine.mergeIncomingTorrents
import com.torrent.ratiobooster.model.TorrentItem
import com.torrent.ratiobooster.rss.RssFeedFetcher
import com.google.android.material.color.MaterialColors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date
import java.util.Locale

class RssFragment : Fragment() {
    private var _binding: FragmentRssBinding? = null
    private val binding get() = _binding!!
    private var items: List<TorrentItem> = emptyList()
    private val adapter = RssAdapter(::addTorrent, ::openTrailer)
    private var loading = false
    private var lastError: String? = null
    private val handler = Handler(Looper.getMainLooper())
    private val statusRefresh = object : Runnable {
        override fun run() {
            if (_binding != null) {
                showStatus()
                handler.postDelayed(this, 15_000)
            }
        }
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = FragmentRssBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        binding.rvRss.layoutManager = LinearLayoutManager(requireContext())
        binding.rvRss.adapter = adapter
        binding.etSearchRss.doAfterTextChanged { showItems() }
        binding.btnRefreshRss.setOnClickListener { refresh() }
        refresh()
    }

    private fun refresh() {
        binding.btnRefreshRss.isEnabled = false
        loading = true
        lastError = null
        showStatus()
        val context = requireContext().applicationContext
        val preferences = AppPreferences(context)
        val feedUrl = preferences.rssFeedUrl
        val startedAt = System.currentTimeMillis()
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                items = withContext(Dispatchers.IO) {
                    try {
                        RssFeedFetcher(context).fetch(preferences, feedUrl).also {
                            preferences.recordRssCheck(feedUrl, startedAt, true, it.size)
                        }
                    } catch (e: Exception) {
                        if (e !is CancellationException) preferences.recordRssCheck(feedUrl, startedAt, false)
                        throw e
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                items = emptyList()
                lastError = e.message ?: "Could not load RSS"
            } finally {
                loading = false
                _binding?.let {
                    it.btnRefreshRss.isEnabled = true
                    showItems()
                }
            }
        }
    }

    private fun showItems() {
        val query = binding.etSearchRss.text.toString().trim()
        val visible = items.filter { rssDisplayTitle(it.title).contains(query, ignoreCase = true) }
        adapter.submit(visible)
        showStatus(visible.size)
    }

    private fun showStatus(visibleCount: Int? = null) {
        val context = context ?: return
        val check = AppPreferences(context).lastRssCheck()
        val lastCheck = if (check == null) "No RSS check yet" else {
            val date = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.MEDIUM).format(Date(check.timestamp))
            val result = if (check.successful) "OK (${check.itemCount} items)" else "Failed"
            "Last check: $date · $result"
        }
        val count = visibleCount ?: items.count {
            rssDisplayTitle(it.title).contains(binding.etSearchRss.text.toString().trim(), ignoreCase = true)
        }
        binding.tvRssStatus.text = when {
            loading -> "Checking RSS…\n$lastCheck"
            lastError != null && check?.successful != true -> "$lastCheck\n$lastError"
            else -> "$lastCheck\n$count items shown. Tap an item to download."
        }
    }

    override fun onResume() {
        super.onResume()
        handler.post(statusRefresh)
    }

    override fun onPause() {
        handler.removeCallbacks(statusRefresh)
        super.onPause()
    }

    private fun addTorrent(item: TorrentItem) {
        AlertDialog.Builder(requireContext())
            .setTitle(rssDisplayTitle(item.title))
            .setMessage("Add this torrent to the download queue?")
            .setPositiveButton("Download") { _, _ ->
                var added = false
                AppPreferences(requireContext()).updateTorrents { existing ->
                    val merged = mergeIncomingTorrents(existing, listOf(item))
                    added = merged.size > existing.size
                    merged
                }
                Toast.makeText(
                    requireContext(),
                    if (added) "Added to download queue" else "Already in download queue",
                    Toast.LENGTH_SHORT
                ).show()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun openTrailer(item: TorrentItem) {
        val query = trailerSearchQuery(item.title)
        val uri = Uri.parse("https://www.youtube.com/results?search_query=" + Uri.encode(query))
        try { startActivity(Intent(Intent.ACTION_VIEW, uri)) }
        catch (_: Exception) { Toast.makeText(requireContext(), "YouTube sa nepodarilo otvoriť", Toast.LENGTH_SHORT).show() }
    }

    override fun onDestroyView() {
        binding.rvRss.adapter = null
        _binding = null
        super.onDestroyView()
    }
}

internal fun rssDisplayTitle(title: String): String =
    title.replace(Regex("""^\s*\[TORRENT]\s*""", RegexOption.IGNORE_CASE), "")

internal fun trailerSearchQuery(title: String): String {
    var q = rssDisplayTitle(title)
    q = q.replace(Regex("""\bS\d{1,2}E\d{1,3}\b.*$""", RegexOption.IGNORE_CASE), "")
    q = q.replace(Regex("""\b(2160p|1080p|720p|480p|4K|HDR|DV|WEB[- ]?DL|WEBRip|BluRay|BDRip|HDTV|x264|x265|HEVC|AV1|AAC|AC3|DTS|PROPER|REPACK|EXTENDED|UNRATED)\b.*$""", RegexOption.IGNORE_CASE), "")
    q = q.replace(Regex("""[._\[\]()]"""), " ").replace(Regex("""\s+"""), " ").trim(' ', '-', '–')
    return (q.ifBlank { rssDisplayTitle(title) } + " trailer").trim()
}

private class RssAdapter(private val onClick: (TorrentItem) -> Unit, private val onTrailer: (TorrentItem) -> Unit) :
    RecyclerView.Adapter<RssAdapter.ViewHolder>() {
    private var items: List<TorrentItem> = emptyList()

    fun submit(newItems: List<TorrentItem>) {
        items = newItems
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val binding = ItemRssBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return ViewHolder(binding)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        val item = items[position]
        val binding = holder.binding
        binding.tvRssTitle.text = rssDisplayTitle(item.title)
        binding.tvRssSeeders.text = item.feedSeeders?.toString() ?: "—"
        binding.tvRssLeechers.text = item.feedLeechers?.toString() ?: "—"
        binding.tvRssSize.text = item.feedSizeBytes?.let {
            String.format(Locale.US, "%.2f", it.toDouble() / (1024.0 * 1024.0 * 1024.0))
        } ?: "▶"
        binding.tvRssTrailer.setOnClickListener { onTrailer(item) }
        if (item.feedSizeBytes == null) binding.tvRssSize.setOnClickListener { onTrailer(item) } else binding.tvRssSize.setOnClickListener(null)
        val colorAttr = if (position % 2 == 0) {
            com.google.android.material.R.attr.colorSurface
        } else {
            com.google.android.material.R.attr.colorSurfaceVariant
        }
        binding.root.setBackgroundColor(MaterialColors.getColor(binding.root, colorAttr))
        binding.tvRssSeeders.contentDescription = "Seeders: ${item.feedSeeders ?: "unknown"}"
        binding.tvRssLeechers.contentDescription = "Leechers: ${item.feedLeechers ?: "unknown"}"
        binding.tvRssSize.contentDescription = if (item.feedSizeBytes == null) {
            "YouTube trailer"
        } else {
            String.format(Locale.US, "Size: %.2f GB", item.feedSizeBytes.toDouble() / (1024.0 * 1024.0 * 1024.0))
        }
        holder.itemView.setOnClickListener { onClick(item) }
    }

    override fun getItemCount(): Int = items.size

    class ViewHolder(val binding: ItemRssBinding) : RecyclerView.ViewHolder(binding.root)
}
