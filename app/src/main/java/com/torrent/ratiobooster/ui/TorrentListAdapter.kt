package com.torrent.ratiobooster.ui

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.torrent.ratiobooster.databinding.ItemTorrentBinding
import com.torrent.ratiobooster.model.TorrentItem
import java.util.Locale

class TorrentListAdapter(
    private val onClick: (TorrentItem) -> Unit,
    private val onLongClick: (TorrentItem) -> Unit,
    private val onToggle: (TorrentItem) -> Unit,
    private val onRecheck: (TorrentItem) -> Unit
) :
    ListAdapter<TorrentItem, TorrentListAdapter.TorrentViewHolder>(DiffCallback) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): TorrentViewHolder {
        val binding = ItemTorrentBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return TorrentViewHolder(binding)
    }

    override fun onBindViewHolder(holder: TorrentViewHolder, position: Int) {
        val torrent = getItem(position)
        holder.bind(torrent)
        holder.itemView.setOnClickListener { onClick(torrent) }
        holder.itemView.setOnLongClickListener { onLongClick(torrent); true }
        holder.binding.btnTorrentToggle.setOnClickListener { onToggle(torrent) }
        holder.binding.btnTorrentRecheck.setOnClickListener { onRecheck(torrent) }
    }

    class TorrentViewHolder(val binding: ItemTorrentBinding) : RecyclerView.ViewHolder(binding.root) {
        fun bind(torrent: TorrentItem) {
            binding.tvTorrentTitle.text = torrent.title
            binding.tvTorrentState.text = if (torrent.uploadMode == true) "UPLOAD ONLY" else torrent.state.name
            binding.pbTorrentProgress.progress = torrent.progressPercent.toInt()
            binding.tvTorrentProgress.text = if (torrent.sizeBytes > 0) "${torrent.progressPercent.toInt()}%" else "—"
            binding.tvTorrentPeers.text = "S: ${torrent.seeders} | L: ${torrent.leechers}"
            binding.tvTorrentDemand.text = String.format(
                Locale.US, "Potenciál: %.1f%s", torrent.demandScore,
                if (torrent.freeleech) " • FREELEECH" else ""
            )
            binding.tvTorrentSize.text = String.format(Locale.US, "Size: %.2f GB", torrent.sizeBytes.toDouble() / (1024.0 * 1024.0 * 1024.0))
            binding.tvTorrentRatio.text = String.format(Locale.US, "Ratio: %.2f", torrent.ratio)
            val paused = torrent.pausedByUser || torrent.state == com.torrent.ratiobooster.model.TorrentState.PAUSED
            binding.btnTorrentToggle.setImageResource(if (paused) android.R.drawable.ic_media_play else android.R.drawable.ic_media_pause)
            binding.btnTorrentToggle.contentDescription = binding.root.context.getString(
                if (paused) com.torrent.ratiobooster.R.string.start_torrent else com.torrent.ratiobooster.R.string.pause_torrent
            )
            binding.btnTorrentToggle.isEnabled = torrent.deleteFilesRequest == null
            binding.btnTorrentRecheck.isEnabled = torrent.recheckRequest == null && torrent.deleteFilesRequest == null
            binding.tvTorrentDownload.text = binding.root.context.getString(
                com.torrent.ratiobooster.R.string.torrent_download_speed,
                formatTransferRate(torrent.downloadBytesPerSecond)
            )
            binding.tvTorrentUpload.text = binding.root.context.getString(
                com.torrent.ratiobooster.R.string.torrent_upload_speed,
                formatTransferRate(torrent.uploadBytesPerSecond)
            )
        }

    }

    companion object DiffCallback : DiffUtil.ItemCallback<TorrentItem>() {
        override fun areItemsTheSame(oldItem: TorrentItem, newItem: TorrentItem): Boolean = oldItem.id == newItem.id
        override fun areContentsTheSame(oldItem: TorrentItem, newItem: TorrentItem): Boolean = oldItem == newItem
    }
}

internal fun formatTransferRate(bytesPerSecond: Int): String {
    val rate = bytesPerSecond.coerceAtLeast(0)
    return if (rate >= 1_000_000) String.format(Locale.US, "%.1f MB/s", rate / 1_000_000.0)
    else String.format(Locale.US, "%.1f kB/s", rate / 1_000.0)
}
