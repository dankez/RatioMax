package com.torrent.ratiobooster.engine

import java.net.URI
import java.net.URLDecoder
import java.util.Locale

internal data class MagnetLink(val hash: String, val title: String, val peers: List<Pair<String, Int>>)

internal fun parseMagnetLink(value: String): MagnetLink {
    require(value.length <= 8192 && value.startsWith("magnet:?", ignoreCase = true)) { "Invalid magnet link" }
    val uri = URI(value)
    require(uri.scheme.equals("magnet", ignoreCase = true))
    val parameters = uri.rawSchemeSpecificPart.removePrefix("?").split("&").map {
        val pair = it.split("=", limit = 2)
        URLDecoder.decode(pair[0], "UTF-8") to URLDecoder.decode(pair.getOrElse(1) { "" }, "UTF-8")
    }
    val hashes = parameters.filter { it.first.equals("xt", true) }.mapNotNull { (_, raw) ->
        val xt = raw.lowercase(Locale.ROOT)
        when {
            xt.matches(Regex("urn:btih:[0-9a-f]{40}")) -> xt.substringAfterLast(':')
            xt.matches(Regex("urn:btih:[a-z2-7]{32}")) -> base32Hash(xt.substringAfterLast(':'))
            xt.matches(Regex("urn:btmh:1220[0-9a-f]{64}")) -> xt.substringAfter("urn:btmh:1220")
            else -> null
        }
    }
    val hash = hashes.firstOrNull() ?: throw IllegalArgumentException("Magnet has no valid info hash")
    val title = parameters.firstOrNull { it.first.equals("dn", true) }?.second
        ?.replace(Regex("[\\p{Cntrl}]"), " ")?.trim()?.take(200).orEmpty().ifEmpty { hash }
    val peers = parameters.filter { it.first.equals("x.pe", true) }.take(50).mapNotNull { (_, peer) ->
        val split = peer.lastIndexOf(':')
        if (split <= 0) return@mapNotNull null
        val address = peer.substring(0, split).removePrefix("[").removeSuffix("]")
        val port = peer.substring(split + 1).toIntOrNull()
        if (address.isEmpty() || port == null || port !in 1..65535) null else address to port
    }
    return MagnetLink(hash, title, peers)
}

private fun base32Hash(value: String): String {
    var bits = 0
    var buffer = 0
    val bytes = ByteArray(20)
    var index = 0
    for (char in value.uppercase(Locale.ROOT)) {
        val digit = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567".indexOf(char)
        buffer = (buffer shl 5) or digit
        bits += 5
        if (bits >= 8) {
            bits -= 8
            bytes[index++] = (buffer shr bits).toByte()
        }
    }
    return bytes.joinToString("") { "%02x".format(it.toInt() and 0xff) }
}
