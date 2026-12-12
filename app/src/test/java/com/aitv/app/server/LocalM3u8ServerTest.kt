package com.aitv.app.server

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.HttpURLConnection
import java.net.URL

class LocalM3u8ServerTest {

    @After
    fun tearDown() {
        LocalM3u8Server.stop()
    }

    @Test
    fun registers_and_serves_stripped_m3u8_over_loopback() {
        val content = """
            #EXTM3U
            #EXT-X-VERSION:3
            #EXTINF:10.0,
            https://cdn.example.com/seg_0.ts
            #EXT-X-ENDLIST
        """.trimIndent() + "\n"

        val urlStr = LocalM3u8Server.register(content)
        assertNotNull(urlStr)
        assertTrue(urlStr!!.startsWith("http://127.0.0.1:"))
        assertTrue(LocalM3u8Server.isRunning())
        assertTrue(LocalM3u8Server.isEntryActive(urlStr))

        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 3000
            readTimeout = 3000
        }
        try {
            assertEquals(200, conn.responseCode)
            assertTrue(conn.contentType.orEmpty().contains("application/vnd.apple.mpegurl"))
            val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            assertEquals(content, body)
        } finally {
            conn.disconnect()
        }

        val headConn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "HEAD"
            connectTimeout = 3000
            readTimeout = 3000
        }
        try {
            assertEquals(200, headConn.responseCode)
            assertEquals(content.toByteArray(Charsets.UTF_8).size, headConn.contentLength)
        } finally {
            headConn.disconnect()
        }

        val missingUrl = urlStr.substringBeforeLast("/") + "/missing.m3u8"
        val notFoundConn = (URL(missingUrl).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 3000
            readTimeout = 3000
        }
        try {
            assertEquals(404, notFoundConn.responseCode)
        } finally {
            notFoundConn.disconnect()
        }

        LocalM3u8Server.stop()
        assertFalse(LocalM3u8Server.isRunning())
        assertFalse(LocalM3u8Server.isEntryActive(urlStr))
    }
}
