package com.torrent.ratiobooster.rss

import com.torrent.ratiobooster.model.TorrentItem
import com.torrent.ratiobooster.model.TorrentState
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.URI
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.parsers.ParserConfigurationException
import org.xml.sax.SAXException

class RssFeedParser {

    fun parse(inputStream: InputStream): List<TorrentItem> {
        val torrents = mutableListOf<TorrentItem>()
        val dbFactory = DocumentBuilderFactory.newInstance()
        dbFactory.isNamespaceAware = true
        try {
            dbFactory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
        } catch (_: ParserConfigurationException) {
            // Android's built-in parser does not expose this feature.
        }
        val dBuilder = dbFactory.newDocumentBuilder()
        dBuilder.setEntityResolver { _, _ -> throw SAXException("External XML entities are not permitted") }
        val doc = dBuilder.parse(ByteArrayInputStream(readSafeXml(inputStream)))
        doc.documentElement.normalize()
        val rootName = doc.documentElement.localName ?: doc.documentElement.tagName
        require(rootName.equals("rss", true) || rootName.equals("feed", true) ||
            rootName.equals("RDF", true)) { "Response is not an RSS or Atom feed" }

        val itemList = doc.getElementsByTagName("item")
        val entryList = doc.getElementsByTagName("entry")

        val nodes = if (itemList.length > 0) itemList else entryList

        for (i in 0 until nodes.length) {
            val node = nodes.item(i)
            if (node.nodeType == org.w3c.dom.Node.ELEMENT_NODE) {
                val element = node as org.w3c.dom.Element

                val title = element.getElementsByTagName("title").item(0)?.textContent

                var rawLink: String? = null
                val linkNodes = element.getElementsByTagName("link")
                if (linkNodes.length > 0) {
                    val linkEl = linkNodes.item(0) as org.w3c.dom.Element
                    rawLink = linkEl.getAttribute("href").ifBlank { linkEl.textContent }
                }

                var enclosureUrl: String? = null
                var sizeBytes: Long? = null
                val enclosureNodes = element.getElementsByTagName("enclosure")
                if (enclosureNodes.length > 0) {
                    val encEl = enclosureNodes.item(0) as org.w3c.dom.Element
                    enclosureUrl = encEl.getAttribute("url").takeIf { it.isNotBlank() }
                    sizeBytes = encEl.getAttribute("length").toLongOrNull()
                }

                val seedersStr = element.getElementsByTagName("seeders").item(0)?.textContent
                val leechersStr = element.getElementsByTagName("leechers").item(0)?.textContent
                val sizeStr = listOf("size", "torrent:size", "contentLength", "length")
                    .firstNotNullOfOrNull { element.getElementsByTagName(it).item(0)?.textContent }
                    ?: element.getElementsByTagNameNS("*", "size").item(0)?.textContent
                val description = element.getElementsByTagName("description").item(0)?.textContent.orEmpty()
                val categoryText = element.getElementsByTagName("category").item(0)?.textContent.orEmpty()
                val freeleechText = element.getElementsByTagName("freeleech").item(0)?.textContent.orEmpty()
                val freeleech = freeleechText.equals("true", true) || freeleechText == "1" ||
                    listOf(title.orEmpty(), description, categoryText).any {
                        it.contains("freeleech", true) || it.contains("free leech", true) ||
                            it.contains("[FL]", true)
                    }
                val publishedText = element.getElementsByTagName("pubDate").item(0)?.textContent
                    ?: element.getElementsByTagName("published").item(0)?.textContent
                    ?: element.getElementsByTagName("updated").item(0)?.textContent
                val publishedTimestamp = parsePublishedTimestamp(publishedText) ?: System.currentTimeMillis()

                val parsedSeeders = seedersStr?.toIntOrNull() ?: 1
                val parsedLeechers = leechersStr?.toIntOrNull() ?: 0
                val feedSize = sizeBytes?.takeIf { it > 0 } ?: parseSizeBytes(sizeStr) ?: parseSizeBytes(description) ?: parseSizeBytes(title)
                val parsedSize = feedSize ?: (1024L * 1024L * 500L)

                val targetUrl = enclosureUrl ?: rawLink
                val downloadUrl = transformToDownloadUrl(targetUrl)

                if (!title.isNullOrBlank() && !downloadUrl.isNullOrBlank()) {
                    val extractedSeeders = parseNumberPattern(title, listOf("seeders", "seeds", "s:")) ?: parsedSeeders
                    val extractedLeechers = parseNumberPattern(title, listOf("leechers", "leeches", "l:")) ?: parsedLeechers
                    val feedSeeders = parseNumberPattern(title, listOf("seeders", "seeds", "s:"))
                        ?: seedersStr?.trim()?.toIntOrNull()
                        ?: parseNumberPattern(description, listOf("seeders", "seeds"))
                    val feedLeechers = parseNumberPattern(title, listOf("leechers", "leeches", "l:"))
                        ?: leechersStr?.trim()?.toIntOrNull()
                        ?: parseNumberPattern(description, listOf("leechers", "leeches"))

                    torrents.add(
                        TorrentItem(
                            id = UUID.nameUUIDFromBytes(downloadUrl.toByteArray()).toString(),
                            title = title,
                            downloadUrl = downloadUrl,
                            sizeBytes = parsedSize,
                            seeders = extractedSeeders,
                            leechers = extractedLeechers,
                            addedTimestamp = publishedTimestamp,
                            state = TorrentState.QUEUED,
                            feedSeeders = feedSeeders?.takeIf { it >= 0 },
                            feedLeechers = feedLeechers?.takeIf { it >= 0 },
                            feedSizeBytes = feedSize,
                            freeleech = freeleech
                        )
                    )
                }
            }
        }

        return torrents
    }

    private fun readSafeXml(input: InputStream): ByteArray {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            require(output.size() + count <= 10 * 1024 * 1024) { "RSS feed is too large" }
            output.write(buffer, 0, count)
        }
        val bytes = output.toByteArray()
        val charset = when {
            bytes.size >= 4 &&
                ((bytes[0] == 0.toByte() && bytes[1] == 0.toByte()) ||
                    (bytes[2] == 0.toByte() && bytes[3] == 0.toByte())) ->
                throw SAXException("Unsupported XML encoding")
            bytes.size >= 2 && bytes[0] == 0.toByte() -> StandardCharsets.UTF_16BE
            bytes.size >= 2 && bytes[1] == 0.toByte() -> StandardCharsets.UTF_16LE
            bytes.size >= 2 && bytes[0] == 0xfe.toByte() && bytes[1] == 0xff.toByte() -> StandardCharsets.UTF_16BE
            bytes.size >= 2 && bytes[0] == 0xff.toByte() && bytes[1] == 0xfe.toByte() -> StandardCharsets.UTF_16LE
            else -> StandardCharsets.UTF_8
        }
        val xml = try {
            charset.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
        } catch (_: Exception) {
            throw SAXException("Unsupported XML encoding")
        }
        val declared = Regex("""^\uFEFF?\s*<\?xml\s+[^?]*\bencoding\s*=\s*['"]([^'"]+)['"]""",
            RegexOption.IGNORE_CASE).find(xml)?.groupValues?.get(1)
        if (declared != null && declared.uppercase(Locale.ROOT) !in
            setOf("UTF-8", "UTF-16", "UTF-16BE", "UTF-16LE")
        ) throw SAXException("Unsupported XML encoding")
        if (xml.contains("<!DOCTYPE")) throw SAXException("XML DOCTYPE is not permitted")
        return bytes
    }

    fun transformToDownloadUrl(url: String?): String? {
        if (url == null) return null
        val uri = try { URI(url) } catch (_: Exception) { return url }
        if (uri.host?.equals("sktorrent.eu", ignoreCase = true) == true &&
            uri.path == "/torrent/details.php"
        ) {
            val id = uri.rawQuery?.split("&")?.firstOrNull { it.startsWith("id=") }
            if (id != null) return "https://sktorrent.eu/torrent/download.php?$id"
        }
        return url
    }

    private fun parsePublishedTimestamp(value: String?): Long? {
        if (value.isNullOrBlank()) return null
        val formats = listOf(
            "EEE, dd MMM yyyy HH:mm:ss Z",
            "yyyy-MM-dd'T'HH:mm:ssXXX",
            "yyyy-MM-dd'T'HH:mm:ss.SSSXXX",
            "yyyy-MM-dd'T'HH:mm:ss'Z'",
            "yyyy-MM-dd HH:mm:ss"
        )
        for (pattern in formats) {
            try {
                val formatter = SimpleDateFormat(pattern, Locale.US)
                if (pattern.endsWith("'Z'")) formatter.timeZone = TimeZone.getTimeZone("UTC")
                else if (pattern == "yyyy-MM-dd HH:mm:ss") formatter.timeZone = TimeZone.getTimeZone("UTC")
                formatter.isLenient = false
                val parsed = formatter.parse(value.trim())
                if (parsed != null) return parsed.time
            } catch (_: Exception) {
            }
        }
        return null
    }

    private fun parseSizeBytes(value: String?): Long? {
        if (value.isNullOrBlank()) return null
        val text = value.replace("\u00A0", " ").trim()
        text.replace(Regex("[^0-9]"), "").toLongOrNull()?.takeIf { text.all { it.isDigit() || it.isWhitespace() || it == '.' || it == ',' } && it > 0 }?.let { return it }
        val m = Regex("""(\d+(?:[.,]\d+)?)\s*(TB|GB|MB|KB|B)\b""", RegexOption.IGNORE_CASE).find(text) ?: return null
        val amount = m.groupValues[1].replace(',', '.').toDoubleOrNull() ?: return null
        val mult = when (m.groupValues[2].uppercase(Locale.ROOT)) {
            "TB" -> 1024.0*1024*1024*1024; "GB" -> 1024.0*1024*1024; "MB" -> 1024.0*1024; "KB" -> 1024.0; else -> 1.0
        }
        return (amount * mult).toLong().takeIf { it > 0 }
    }

    private fun parseNumberPattern(text: String, keywords: List<String>): Int? {
        val lowerText = text.lowercase()
        for (keyword in keywords) {
            val idx = lowerText.indexOf(keyword)
            if (idx != -1) {
                val sub = lowerText.substring(idx + keyword.length).trim()
                val match = Regex("""^:?\s*(\d+)""").find(sub)
                if (match != null) {
                    return match.groupValues[1].toIntOrNull()
                }
            }
        }
        return null
    }
}
