package com.aitv.app.server

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class RemoteControlServerTest {

    private var testPort: Int = 0

    @Before
    fun setUp() {
        RemoteControlServer.stop()
        RemoteControlServer.clearCallbacks()
        val started = RemoteControlServer.startOnPort(39256)
        assertTrue("RemoteControlServer should start, error=${RemoteControlServer.getLastError()}", started)
        assertTrue(RemoteControlServer.isRunning())
        assertNull(RemoteControlServer.getLastError())
        testPort = RemoteControlServer.getPort()
    }

    @After
    fun tearDown() {
        RemoteControlServer.stop()
        RemoteControlServer.clearCallbacks()
        assertFalse(RemoteControlServer.isRunning())
    }

    private fun openConnection(path: String, method: String = "GET"): HttpURLConnection {
        val url = URL("http://127.0.0.1:$testPort$path")
        return (url.openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 3000
            readTimeout = 3000
            instanceFollowRedirects = false
        }
    }

    private fun readBody(conn: HttpURLConnection): String {
        val stream = if (conn.responseCode in 200..399) conn.inputStream else conn.errorStream
        return stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
    }

    @Test
    fun pingReturns200AndJson() {
        val conn = openConnection("/api/ping")
        try {
            assertEquals(200, conn.responseCode)
            assertTrue(conn.contentType.orEmpty().contains("application/json"))
            assertEquals("""{"pong":true}""", readBody(conn))
        } finally {
            conn.disconnect()
        }
    }

    @Test
    fun headPingReturns200WithEmptyBody() {
        val conn = openConnection("/api/ping", method = "HEAD")
        try {
            assertEquals(200, conn.responseCode)
            assertEquals("", readBody(conn))
        } finally {
            conn.disconnect()
        }
    }

    @Test
    fun rootRedirectsToRemoteControl() {
        val conn = openConnection("/")
        try {
            assertEquals(302, conn.responseCode)
            assertEquals("/remote_control", conn.getHeaderField("Location"))
        } finally {
            conn.disconnect()
        }
    }

    @Test
    fun remoteControlHtmlIsServedCompletelyWithUtf8() {
        val conn = openConnection("/remote_control")
        try {
            assertEquals(200, conn.responseCode)
            assertTrue(conn.contentType.orEmpty().contains("text/html"))
            val html = readBody(conn)
            assertTrue(html.contains("<title>AiTV Remote</title>"))
            assertTrue(html.contains("输入文本"))
            assertTrue(html.contains("按回车键发送"))
            assertTrue(html.trimEnd().endsWith("</html>"))
        } finally {
            conn.disconnect()
        }
    }

    @Test
    fun postKeyInvokesCallbackAndRejectsInvalidInput() {
        val received = AtomicInteger(-1)
        val latch = CountDownLatch(1)
        RemoteControlServer.setKeyEventCallback { keyCode ->
            received.set(keyCode)
            latch.countDown()
        }

        val okConn = openConnection("/api/key", method = "POST")
        try {
            okConn.doOutput = true
            okConn.outputStream.use { it.write("23".toByteArray(Charsets.UTF_8)) }
            assertEquals(200, okConn.responseCode)
            assertEquals("""{"success":true}""", readBody(okConn))
        } finally {
            okConn.disconnect()
        }

        assertTrue(latch.await(2, TimeUnit.SECONDS))
        assertEquals(23, received.get())

        val badConn = openConnection("/api/key", method = "POST")
        try {
            badConn.doOutput = true
            badConn.outputStream.use { it.write("not-a-number".toByteArray(Charsets.UTF_8)) }
            assertEquals(400, badConn.responseCode)
        } finally {
            badConn.disconnect()
        }
    }

    @Test
    fun postTextSupportsUtf8ChineseAndRejectsBlank() {
        val received = AtomicReference<String?>(null)
        val latch = CountDownLatch(1)
        RemoteControlServer.setTextInputCallback { text ->
            received.set(text)
            latch.countDown()
        }

        val payload = "流浪地球 2"
        val okConn = openConnection("/api/text", method = "POST")
        try {
            okConn.doOutput = true
            okConn.setRequestProperty("Content-Type", "text/plain; charset=utf-8")
            okConn.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
            assertEquals(200, okConn.responseCode)
            assertEquals("""{"success":true}""", readBody(okConn))
        } finally {
            okConn.disconnect()
        }

        assertTrue(latch.await(2, TimeUnit.SECONDS))
        assertEquals(payload, received.get())

        val blankConn = openConnection("/api/text", method = "POST")
        try {
            blankConn.doOutput = true
            blankConn.outputStream.use { it.write("   ".toByteArray(Charsets.UTF_8)) }
            assertEquals(400, blankConn.responseCode)
        } finally {
            blankConn.disconnect()
        }
    }

    @Test
    fun unknownPathReturns404() {
        val conn = openConnection("/does-not-exist")
        try {
            assertEquals(404, conn.responseCode)
        } finally {
            conn.disconnect()
        }
    }

    @Test
    fun fallsBackToNextPortWhenStartPortIsOccupied() {
        RemoteControlServer.stop()
        ServerSocket().use { blocker ->
            blocker.reuseAddress = true
            blocker.bind(InetSocketAddress("0.0.0.0", 0))
            val occupiedPort = blocker.localPort

            val started = RemoteControlServer.startOnPort(occupiedPort)
            assertTrue(started)
            assertTrue(RemoteControlServer.isRunning())
            assertTrue(RemoteControlServer.getPort() > occupiedPort)
            testPort = RemoteControlServer.getPort()

            val conn = openConnection("/api/ping")
            try {
                assertEquals(200, conn.responseCode)
                assertEquals("""{"pong":true}""", readBody(conn))
            } finally {
                conn.disconnect()
            }
        }
    }
}
