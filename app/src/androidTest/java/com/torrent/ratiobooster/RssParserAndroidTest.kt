package com.torrent.ratiobooster

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.torrent.ratiobooster.rss.RssFeedParser
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets
import org.xml.sax.SAXException

@RunWith(AndroidJUnit4::class)
class RssParserAndroidTest {
    @Test
    fun androidParserReadsRss() {
        val xml = "<rss><channel><item><title>Example</title><link>https://example.com/a.torrent</link></item></channel></rss>"
        val items = RssFeedParser().parse(ByteArrayInputStream(xml.toByteArray()))
        assertEquals("Example", items.single().title)
    }

    @Test
    fun androidParserRejectsDoctypeInUtf8AndUtf16() {
        val xml = """<?xml version="1.0"?><!DOCTYPE rss [<!ENTITY xxe SYSTEM "file:///etc/passwd">]><rss><item><title>&xxe;</title></item></rss>"""
        for (charset in listOf(StandardCharsets.UTF_8, StandardCharsets.UTF_16LE, StandardCharsets.UTF_16BE)) {
            try {
                RssFeedParser().parse(ByteArrayInputStream(xml.toByteArray(charset)))
                fail("XML DOCTYPE must be rejected")
            } catch (_: SAXException) {
            }
        }
    }

}
