package com.aitv.app.server

import android.util.Log
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicInteger

/**
 * 遥控器 Web 服务器（纯 JDK ServerSocket 轻量 HTTP/1.1 实现，无 Ktor/Netty 依赖，避免 Android R8 裁剪崩溃）
 */
object RemoteControlServer {
    private const val TAG = "RemoteControlServer"
    private const val START_PORT = 28256
    private const val MAX_PORT_ATTEMPTS = 100
    private const val SOCKET_TIMEOUT_MS = 5000
    private const val MAX_HEADER_BYTES = 16 * 1024
    private const val MAX_BODY_BYTES = 64 * 1024
    private const val WORKER_POOL_SIZE = 4

    private val lock = Any()
    private val workerCounter = AtomicInteger(1)

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var acceptThread: Thread? = null

    @Volatile
    private var workerPool: ExecutorService? = null

    @Volatile
    private var currentPort: Int = START_PORT

    @Volatile
    private var lastError: String? = null

    @Volatile
    private var keyEventCallback: ((Int) -> Unit)? = null

    @Volatile
    private var textInputCallback: ((String) -> Unit)? = null

    fun getPort(): Int = currentPort

    fun isRunning(): Boolean {
        val socket = serverSocket ?: return false
        return !socket.isClosed && socket.isBound
    }

    fun getLastError(): String? = lastError

    fun setKeyEventCallback(callback: (Int) -> Unit) {
        keyEventCallback = callback
    }

    fun setTextInputCallback(callback: (String) -> Unit) {
        textInputCallback = callback
    }

    /**
     * 清空遥控回调。MainActivity 在 onDestroy（非配置变更）时调用，
     * 否则本单例会一直持有已销毁的 Activity（回调 lambda 捕获了 Activity）造成泄漏。
     */
    fun clearCallbacks() {
        keyEventCallback = null
        textInputCallback = null
    }

    fun start(): Boolean = startOnPort(START_PORT)

    /**
     * 确保服务处于运行状态；若未启动或已异常关闭则尝试重新绑定。
     */
    fun ensureStarted(): Boolean {
        if (isRunning()) return true
        return start()
    }

    internal fun startOnPort(startPort: Int): Boolean {
        synchronized(lock) {
            if (isRunning()) {
                logD("Server already running on port $currentPort")
                return true
            }
            stopLocked()

            var lastBindError: String? = null
            for (i in 0 until MAX_PORT_ATTEMPTS) {
                val port = startPort + i
                var socket: ServerSocket? = null
                try {
                    socket = ServerSocket().apply {
                        reuseAddress = true
                        bind(InetSocketAddress("0.0.0.0", port), 50)
                    }
                    val pool = Executors.newFixedThreadPool(WORKER_POOL_SIZE) { runnable ->
                        Thread(runnable, "RemoteControl-Worker-${workerCounter.getAndIncrement()}").apply {
                            isDaemon = true
                        }
                    }
                    val boundPort = socket.localPort
                    val activeSocket = socket
                    val acceptor = Thread({ acceptLoop(activeSocket, pool) }, "RemoteControl-Accept").apply {
                        isDaemon = true
                    }

                    serverSocket = activeSocket
                    workerPool = pool
                    acceptThread = acceptor
                    currentPort = boundPort
                    lastError = null

                    acceptor.start()
                    logI("Remote control server started on 0.0.0.0:$boundPort")
                    return true
                } catch (t: Throwable) {
                    runCatching { socket?.close() }
                    lastBindError = "${t::class.java.simpleName}: ${t.message ?: "bind failed"}"
                    logW("Failed to bind remote control server on port $port: $lastBindError")
                }
            }

            lastError = lastBindError ?: "端口 $startPort..${startPort + MAX_PORT_ATTEMPTS - 1} 均不可用"
            logE("Failed to start remote control server: $lastError")
            return false
        }
    }

    fun stop() {
        synchronized(lock) {
            stopLocked()
        }
        logI("Remote control server stopped")
    }

    private fun stopLocked() {
        runCatching { serverSocket?.close() }
        serverSocket = null
        acceptThread?.interrupt()
        acceptThread = null
        workerPool?.shutdownNow()
        workerPool = null
    }

    private fun acceptLoop(socket: ServerSocket, pool: ExecutorService) {
        while (!socket.isClosed) {
            val client = try {
                socket.accept()
            } catch (_: SocketException) {
                break
            } catch (t: Throwable) {
                if (socket.isClosed) break
                logW("Accept error: ${t.message}")
                continue
            }

            try {
                pool.execute { handleClient(client) }
            } catch (_: RejectedExecutionException) {
                runCatching { client.close() }
                break
            } catch (t: Throwable) {
                runCatching { client.close() }
                logW("Failed to dispatch client connection: ${t.message}")
            }
        }
    }

    private fun handleClient(client: Socket) {
        client.use { socket ->
            try {
                socket.soTimeout = SOCKET_TIMEOUT_MS
                val input = BufferedInputStream(socket.getInputStream())
                val output = socket.getOutputStream()

                val rawHeaderBytes = readHeaderBytes(input) ?: return
                if (rawHeaderBytes.isEmpty()) return

                val headerText = String(rawHeaderBytes, Charsets.ISO_8859_1)
                val lines = headerText.split("\r\n", "\n")
                val requestLine = lines.firstOrNull()?.trim().orEmpty()
                val parts = requestLine.split(" ").filter { it.isNotEmpty() }
                if (parts.size < 2) {
                    writeResponse(output, 400, "Bad Request", "text/plain; charset=utf-8", "Bad Request")
                    return
                }

                val method = parts[0].uppercase(Locale.US)
                val path = parts[1].substringBefore('?')

                val headers = HashMap<String, String>(lines.size)
                for (index in 1 until lines.size) {
                    val line = lines[index]
                    val colonIndex = line.indexOf(':')
                    if (colonIndex > 0) {
                        val name = line.substring(0, colonIndex).trim().lowercase(Locale.US)
                        val value = line.substring(colonIndex + 1).trim()
                        headers[name] = value
                    }
                }

                if (headers["expect"]?.equals("100-continue", ignoreCase = true) == true) {
                    output.write("HTTP/1.1 100 Continue\r\n\r\n".toByteArray(Charsets.US_ASCII))
                    output.flush()
                }

                val bodyBytes = when {
                    headers["transfer-encoding"]?.contains("chunked", ignoreCase = true) == true -> {
                        readChunkedBody(input) ?: run {
                            writeResponse(output, 400, "Bad Request", "text/plain; charset=utf-8", "Invalid chunked body")
                            return
                        }
                    }
                    headers.containsKey("content-length") -> {
                        val contentLength = headers["content-length"]?.toIntOrNull()
                        if (contentLength == null || contentLength < 0) {
                            writeResponse(output, 400, "Bad Request", "text/plain; charset=utf-8", "Invalid Content-Length")
                            return
                        }
                        if (contentLength > MAX_BODY_BYTES) {
                            writeResponse(output, 413, "Payload Too Large", "text/plain; charset=utf-8", "Payload Too Large")
                            return
                        }
                        readFixedBody(input, contentLength) ?: run {
                            writeResponse(output, 400, "Bad Request", "text/plain; charset=utf-8", "Incomplete request body")
                            return
                        }
                    }
                    else -> ByteArray(0)
                }

                val headOnly = method == "HEAD"
                when {
                    method == "OPTIONS" -> {
                        writeResponse(
                            output = output,
                            statusCode = 204,
                            reason = "No Content",
                            contentType = "text/plain; charset=utf-8",
                            body = "",
                            extraHeaders = mapOf("Allow" to "GET, HEAD, POST, OPTIONS")
                        )
                    }
                    (method == "GET" || method == "HEAD") && path == "/" -> {
                        writeResponse(
                            output = output,
                            statusCode = 302,
                            reason = "Found",
                            contentType = "text/plain; charset=utf-8",
                            body = "",
                            extraHeaders = mapOf("Location" to "/remote_control"),
                            headOnly = headOnly
                        )
                    }
                    (method == "GET" || method == "HEAD") && path == "/remote_control" -> {
                        writeResponse(
                            output = output,
                            statusCode = 200,
                            reason = "OK",
                            contentType = "text/html; charset=utf-8",
                            body = remoteControlHtml,
                            headOnly = headOnly
                        )
                    }
                    (method == "GET" || method == "HEAD") && path == "/api/ping" -> {
                        writeResponse(
                            output = output,
                            statusCode = 200,
                            reason = "OK",
                            contentType = "application/json; charset=utf-8",
                            body = """{"pong":true}""",
                            headOnly = headOnly
                        )
                    }
                    method == "POST" && path == "/api/key" -> {
                        val keyCode = String(bodyBytes, Charsets.UTF_8).trim().toIntOrNull()
                        if (keyCode != null) {
                            logD("Received key: $keyCode")
                            keyEventCallback?.invoke(keyCode)
                            writeResponse(
                                output = output,
                                statusCode = 200,
                                reason = "OK",
                                contentType = "application/json; charset=utf-8",
                                body = """{"success":true}"""
                            )
                        } else {
                            writeResponse(
                                output = output,
                                statusCode = 400,
                                reason = "Bad Request",
                                contentType = "application/json; charset=utf-8",
                                body = """{"success":false,"error":"invalid keyCode"}"""
                            )
                        }
                    }
                    method == "POST" && path == "/api/text" -> {
                        val text = String(bodyBytes, Charsets.UTF_8).trim()
                        if (text.isNotEmpty()) {
                            logD("Received text: $text")
                            textInputCallback?.invoke(text)
                            writeResponse(
                                output = output,
                                statusCode = 200,
                                reason = "OK",
                                contentType = "application/json; charset=utf-8",
                                body = """{"success":true}"""
                            )
                        } else {
                            writeResponse(
                                output = output,
                                statusCode = 400,
                                reason = "Bad Request",
                                contentType = "application/json; charset=utf-8",
                                body = """{"success":false,"error":"empty text"}"""
                            )
                        }
                    }
                    else -> {
                        writeResponse(
                            output = output,
                            statusCode = 404,
                            reason = "Not Found",
                            contentType = "text/plain; charset=utf-8",
                            body = "Not Found",
                            headOnly = headOnly
                        )
                    }
                }
            } catch (t: Throwable) {
                logD("Client request ended with error: ${t.message}")
            }
        }
    }

    /**
     * 从输入流读取原始 HTTP 请求头字节直到 \r\n\r\n（或 \n\n），严格保留后续 body 字节位置。
     */
    private fun readHeaderBytes(input: InputStream): ByteArray? {
        val buffer = ByteArrayOutputStream(512)
        var b0 = -1
        var b1 = -1
        var b2 = -1
        while (true) {
            val next = input.read()
            if (next == -1) return if (buffer.size() == 0) null else buffer.toByteArray()
            buffer.write(next)
            if (buffer.size() > MAX_HEADER_BYTES) return null

            if (b0 == '\r'.code && b1 == '\n'.code && b2 == '\r'.code && next == '\n'.code) {
                val all = buffer.toByteArray()
                return all.copyOf(all.size - 4)
            }
            if (b2 == '\n'.code && next == '\n'.code) {
                val all = buffer.toByteArray()
                return all.copyOf(all.size - 2)
            }
            b0 = b1
            b1 = b2
            b2 = next
        }
    }

    private fun readFixedBody(input: InputStream, length: Int): ByteArray? {
        if (length == 0) return ByteArray(0)
        val result = ByteArray(length)
        var offset = 0
        while (offset < length) {
            val read = input.read(result, offset, length - offset)
            if (read == -1) return null
            offset += read
        }
        return result
    }

    private fun readChunkedBody(input: InputStream): ByteArray? {
        val output = ByteArrayOutputStream()
        while (true) {
            val sizeLine = readAsciiLine(input) ?: return null
            val chunkSize = sizeLine.substringBefore(';').trim().toIntOrNull(16) ?: return null
            if (chunkSize < 0) return null
            if (chunkSize == 0) {
                // 读取尾部空行结束
                while (true) {
                    val trailer = readAsciiLine(input) ?: break
                    if (trailer.isEmpty()) break
                }
                return output.toByteArray()
            }
            if (output.size() + chunkSize > MAX_BODY_BYTES) return null
            val chunk = readFixedBody(input, chunkSize) ?: return null
            output.write(chunk)
            // 消耗 chunk 后的 CRLF
            readAsciiLine(input) ?: return null
        }
    }

    private fun readAsciiLine(input: InputStream): String? {
        val line = ByteArrayOutputStream(64)
        var prev = -1
        while (true) {
            val next = input.read()
            if (next == -1) return null
            if (next == '\n'.code) {
                val bytes = line.toByteArray()
                val end = if (prev == '\r'.code && bytes.isNotEmpty()) bytes.size - 1 else bytes.size
                return String(bytes, 0, end, Charsets.US_ASCII)
            }
            if (line.size() >= MAX_HEADER_BYTES) return null
            line.write(next)
            prev = next
        }
    }

    private fun writeResponse(
        output: OutputStream,
        statusCode: Int,
        reason: String,
        contentType: String,
        body: String,
        extraHeaders: Map<String, String> = emptyMap(),
        headOnly: Boolean = false
    ) {
        val bodyBytes = body.toByteArray(Charsets.UTF_8)
        val headerBuilder = StringBuilder(256)
            .append("HTTP/1.1 ").append(statusCode).append(' ').append(reason).append("\r\n")
            .append("Content-Type: ").append(contentType).append("\r\n")
            .append("Content-Length: ").append(bodyBytes.size).append("\r\n")
            .append("Cache-Control: no-store\r\n")
            .append("Connection: close\r\n")
        extraHeaders.forEach { (k, v) ->
            headerBuilder.append(k).append(": ").append(v).append("\r\n")
        }
        headerBuilder.append("\r\n")

        output.write(headerBuilder.toString().toByteArray(Charsets.US_ASCII))
        if (!headOnly && bodyBytes.isNotEmpty()) {
            output.write(bodyBytes)
        }
        output.flush()
    }

    private fun logD(msg: String) {
        runCatching { Log.d(TAG, msg) }
    }

    private fun logI(msg: String) {
        runCatching { Log.i(TAG, msg) }
    }

    private fun logW(msg: String) {
        runCatching { Log.w(TAG, msg) }
    }

    private fun logE(msg: String) {
        runCatching { Log.e(TAG, msg) }
    }


    private val remoteControlHtml = """
<!DOCTYPE html>
<html lang="zh">
<head>
    <meta charset="UTF-8">
    <meta name="viewport" content="width=device-width, initial-scale=1.0, user-scalable=no, maximum-scale=1.0">
    <title>AiTV Remote</title>
    <style>
        * { margin: 0; padding: 0; box-sizing: border-box; -webkit-tap-highlight-color: transparent; user-select: none; }
        body {
            font-family: -apple-system, BlinkMacSystemFont, 'SF Pro Display', 'SF Pro Text', sans-serif;
            background: #000;
            min-height: 100vh;
            display: flex;
            flex-direction: column;
            align-items: center;
            justify-content: center;
            padding: 20px;
            color: #fff;
        }
        .remote-body {
            width: 100%;
            max-width: 240px;
            background: linear-gradient(180deg, 
                #5a5a5c 0%, 
                #4a4a4c 2%, 
                #3a3a3c 5%,
                #2c2c2e 50%,
                #252527 95%,
                #1c1c1e 100%);
            border-radius: 48px;
            padding: 30px 30px 48px;
            box-shadow: 
                0 70px 140px rgba(0,0,0,0.9),
                0 0 0 1px rgba(255,255,255,0.08),
                inset 0 1px 0 rgba(255,255,255,0.2),
                inset 0 -1px 0 rgba(0,0,0,0.3);
            display: flex;
            flex-direction: column;
            align-items: center;
            gap: 36px;
            position: relative;
        }
        .power-indicator {
            width: 10px; height: 10px;
            background: #34c759;
            border-radius: 50%;
            box-shadow: 0 0 12px rgba(52,199,89,0.8);
            position: absolute;
            top: 14px;
            left: 50%;
            transform: translateX(-50%);
        }
        .power-indicator.error { background: #ff3b30; box-shadow: 0 0 12px rgba(255,59,48,0.8); }
        .touchpad-ring {
            width: 180px; height: 180px;
            background: linear-gradient(180deg, #0a0a0a 0%, #151515 100%);
            border-radius: 50%;
            padding: 5px;
            box-shadow: 
                inset 0 4px 12px rgba(0,0,0,0.9),
                0 1px 0 rgba(255,255,255,0.1);
            margin-top: 18px;
        }
        .touchpad-inner {
            width: 100%; height: 100%;
            background: linear-gradient(180deg, #2d2d2f 0%, #1d1d1f 100%);
            border-radius: 50%;
            display: flex; align-items: center; justify-content: center;
            position: relative;
            box-shadow: inset 0 1px 0 rgba(255,255,255,0.08);
        }
        .dpad-container {
            width: 150px; height: 150px;
            display: grid;
            grid-template-columns: 1fr 1fr 1fr;
            grid-template-rows: 1fr 1fr 1fr;
            position: relative;
        }
        .dpad-btn {
            background: transparent; border: none;
            display: flex; align-items: center; justify-content: center;
            cursor: pointer; transition: all 0.1s ease; border-radius: 50%;
            position: relative; z-index: 2;
        }
        .dpad-btn:active { background: rgba(255,255,255,0.1); }
        .dpad-btn svg { width: 26px; height: 26px; fill: rgba(255,255,255,0.4); transition: fill 0.1s ease; }
        .dpad-btn:active svg { fill: rgba(255,255,255,0.9); }
        .center-btn {
            grid-column: 2; grid-row: 2;
            width: 60px; height: 60px;
            background: linear-gradient(180deg, #404042 0%, #303032 100%);
            border: none; border-radius: 50%; cursor: pointer;
            box-shadow: 
                0 4px 12px rgba(0,0,0,0.5),
                inset 0 1px 0 rgba(255,255,255,0.15);
            transition: all 0.1s ease;
            justify-self: center; align-self: center;
            position: relative; z-index: 3;
        }
        .center-btn:active { 
            transform: scale(0.95); 
            background: linear-gradient(180deg, #505052 0%, #404042 100%);
        }
        .up-btn { grid-column: 2; grid-row: 1; }
        .down-btn { grid-column: 2; grid-row: 3; }
        .left-btn { grid-column: 1; grid-row: 2; }
        .right-btn { grid-column: 3; grid-row: 2; }
        .btn-row { 
            display: flex; 
            gap: 30px; 
            width: 100%;
            justify-content: center;
        }
        .action-btn {
            width: 66px; height: 66px;
            background: linear-gradient(180deg, #0c0c0c 0%, #181818 100%);
            border: none; border-radius: 50%; cursor: pointer;
            display: flex; align-items: center; justify-content: center;
            box-shadow: 
                inset 0 4px 10px rgba(0,0,0,0.7),
                0 1px 0 rgba(255,255,255,0.08);
            transition: all 0.1s ease;
        }
        .action-btn:active { 
            background: linear-gradient(180deg, #1a1a1a 0%, #252525 100%);
        }
        .action-btn svg { width: 26px; height: 26px; fill: rgba(255,255,255,0.5); transition: fill 0.1s ease; }
        .action-btn:active svg { fill: rgba(255,255,255,0.9); }
        .brand-text {
            font-size: 13px;
            font-weight: 600;
            color: rgba(255,255,255,0.2);
            letter-spacing: 4px;
            text-transform: uppercase;
            margin-top: 275px;
        }
        .modal-overlay {
            position: fixed; top: 0; left: 0; right: 0; bottom: 0;
            display: flex;
            background: rgba(0,0,0,0); 
            -webkit-backdrop-filter: blur(0px) saturate(100%);
            backdrop-filter: blur(0px) saturate(100%);
            align-items: flex-end; justify-content: center; z-index: 100;
            padding-bottom: env(safe-area-inset-bottom, 20px);
            visibility: hidden;
            pointer-events: none;
            transition: background 0.3s ease, backdrop-filter 0.3s ease, -webkit-backdrop-filter 0.3s ease, visibility 0s 0.3s;
        }
        .modal-overlay.show {
            visibility: visible;
            pointer-events: auto;
            background: rgba(0,0,0,0.6);
            -webkit-backdrop-filter: blur(40px) saturate(180%);
            backdrop-filter: blur(40px) saturate(180%);
            transition: background 0.3s ease, backdrop-filter 0.3s ease, -webkit-backdrop-filter 0.3s ease, visibility 0s 0s;
        }
        .modal {
            width: 100%; max-width: 400px;
            background: linear-gradient(180deg, rgba(58,58,60,0.98) 0%, rgba(44,44,46,0.98) 100%);
            border-radius: 14px 14px 0 0;
            overflow: hidden;
            box-shadow: 0 -10px 60px rgba(0,0,0,0.5);
            transform: translateY(100%);
            opacity: 0;
            transition: transform 0.3s cubic-bezier(0.32, 0.72, 0, 1), opacity 0.25s ease;
        }
        .modal-overlay.show .modal { transform: translateY(0); opacity: 1; }
        .modal-header {
            display: flex; align-items: center; justify-content: space-between;
            padding: 14px 16px;
            border-bottom: 1px solid rgba(255,255,255,0.08);
        }
        .modal-header-btn {
            background: none; border: none;
            font-size: 17px; font-weight: 400;
            color: #0a84ff; cursor: pointer;
            padding: 0; min-width: 60px;
        }
        .modal-header-btn:active { opacity: 0.6; }
        .modal-header-btn.send { font-weight: 600; text-align: right; }
        .modal-header-btn.cancel { text-align: left; }
        .modal-title { 
            font-size: 17px; font-weight: 600; color: #fff; 
            text-align: center; flex: 1;
        }
        .modal-body { padding: 16px; }
        .modal-input-wrapper {
            background: rgba(0,0,0,0.2);
            border-radius: 10px;
            border: 1px solid rgba(255,255,255,0.08);
            overflow: hidden;
        }
        .modal-input {
            width: 100%; height: 44px; padding: 0 14px;
            background: transparent; border: none;
            color: #fff; font-size: 17px; outline: none;
        }
        .modal-input::placeholder { color: rgba(255,255,255,0.3); }
        .modal-input:focus { background: rgba(255,255,255,0.03); }
        .modal-hint {
            font-size: 13px; color: rgba(255,255,255,0.4);
            margin-top: 10px; text-align: center;
        }
    </style>
</head>
<body>
    <div class="remote-body">
        <div class="power-indicator" id="indicator"></div>
        <div class="touchpad-ring">
            <div class="touchpad-inner">
                <div class="dpad-container">
                    <button class="dpad-btn up-btn" data-key="19"><svg viewBox="0 0 24 24"><path d="M7.41 15.41L12 10.83l4.59 4.58L18 14l-6-6-6 6z"/></svg></button>
                    <button class="dpad-btn left-btn" data-key="21"><svg viewBox="0 0 24 24"><path d="M15.41 7.41L14 6l-6 6 6 6 1.41-1.41L10.83 12z"/></svg></button>
                    <button class="center-btn" data-key="23"></button>
                    <button class="dpad-btn right-btn" data-key="22"><svg viewBox="0 0 24 24"><path d="M10 6L8.59 7.41 13.17 12l-4.58 4.59L10 18l6-6z"/></svg></button>
                    <button class="dpad-btn down-btn" data-key="20"><svg viewBox="0 0 24 24"><path d="M7.41 8.59L12 13.17l4.59-4.58L18 10l-6 6-6-6z"/></svg></button>
                </div>
            </div>
        </div>
        <div class="btn-row">
            <button class="action-btn" data-key="4"><svg viewBox="0 0 24 24"><path d="M20 11H7.83l5.59-5.59L12 4l-8 8 8 8 1.41-1.41L7.83 13H20v-2z"/></svg></button>
            <button class="action-btn" id="keyboardBtn"><svg viewBox="0 0 24 24"><path d="M20 5H4c-1.1 0-1.99.9-1.99 2L2 17c0 1.1.9 2 2 2h16c1.1 0 2-.9 2-2V7c0-1.1-.9-2-2-2zm-9 3h2v2h-2V8zm0 3h2v2h-2v-2zM8 8h2v2H8V8zm0 3h2v2H8v-2zm-1 2H5v-2h2v2zm0-3H5V8h2v2zm9 7H8v-2h8v2zm0-4h-2v-2h2v2zm0-3h-2V8h2v2zm3 3h-2v-2h2v2zm0-3h-2V8h2v2z"/></svg></button>
        </div>
        <div class="brand-text">AiTV</div>
    </div>
    <div class="modal-overlay" id="modal">
        <div class="modal">
            <div class="modal-header">
                <button class="modal-header-btn cancel" id="cancelBtn">取消</button>
                <div class="modal-title">输入文本</div>
                <button class="modal-header-btn send" id="sendBtn">发送</button>
            </div>
            <div class="modal-body">
                <div class="modal-input-wrapper">
                    <input type="text" class="modal-input" id="textInput" placeholder="请输入...">
                </div>
                <div class="modal-hint">按回车键发送</div>
            </div>
        </div>
    </div>
    <script>
        const indicator = document.getElementById('indicator');
        function setStatus(ok) { indicator.className = 'power-indicator' + (ok ? '' : ' error'); }
        async function sendKey(k) {
            try {
                const r = await fetch('/api/key', { method: 'POST', body: k.toString() });
                setStatus(r.ok);
            } catch (e) { setStatus(false); }
        }
        document.querySelectorAll('[data-key]').forEach(btn => {
            const k = parseInt(btn.dataset.key);
            btn.addEventListener('touchstart', e => { e.preventDefault(); sendKey(k); if(navigator.vibrate) navigator.vibrate(10); });
            btn.addEventListener('click', e => { if(e.pointerType !== 'touch') sendKey(k); });
        });
        const modal = document.getElementById('modal');
        const textInput = document.getElementById('textInput');
        const keyboardBtn = document.getElementById('keyboardBtn');
        const cancelBtn = document.getElementById('cancelBtn');
        const sendBtn = document.getElementById('sendBtn');
        function openModal() { modal.classList.add('show'); setTimeout(() => textInput.focus(), 100); }
        function closeModal() { modal.classList.remove('show'); textInput.value = ''; }
        keyboardBtn.addEventListener('click', openModal);
        cancelBtn.addEventListener('click', closeModal);
        modal.addEventListener('click', e => { if (e.target === modal) closeModal(); });
        async function sendText() {
            const text = textInput.value.trim();
            if (!text) return;
            try {
                const r = await fetch('/api/text', { method: 'POST', body: text });
                if (r.ok) { textInput.value = ''; closeModal(); }
                setStatus(r.ok);
            } catch (e) { setStatus(false); }
        }
        sendBtn.addEventListener('click', sendText);
        textInput.addEventListener('keydown', e => { if (e.key === 'Enter') { e.preventDefault(); sendText(); } });
        document.addEventListener('keydown', e => {
            if (modal.classList.contains('show')) { if (e.key === 'Escape') closeModal(); return; }
            const m = { ArrowUp: 19, ArrowDown: 20, ArrowLeft: 21, ArrowRight: 22, Enter: 23, Escape: 4, Backspace: 4 };
            if (m[e.key]) { e.preventDefault(); sendKey(m[e.key]); }
        });
        setInterval(async () => {
            try {
                const r = await fetch('/api/ping');
                setStatus(r.ok);
            } catch (e) { setStatus(false); }
        }, 2000);
    </script>
</body>
</html>
    """.trimIndent()
}
