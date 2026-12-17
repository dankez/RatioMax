package com.torrent.ratiobooster.engine

import android.content.Context
import com.torrent.ratiobooster.data.AppPreferences
import com.torrent.ratiobooster.model.TorrentItem

internal fun enqueueMagnet(context: Context, value: String): Boolean {
    val link = parseMagnetLink(value)
    val id = "file:${link.hash}"
    var added = false
    AppPreferences(context).updateTorrents { items ->
        if (items.any { it.id == id }) items else {
            added = true
            items + TorrentItem(id, link.title, value, 0, 0, 0)
        }
    }
    return added
}
