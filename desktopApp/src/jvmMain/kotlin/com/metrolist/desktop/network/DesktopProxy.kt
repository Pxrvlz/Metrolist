/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.desktop.network

import com.metrolist.shared.network.AppProxyConfig
import com.metrolist.shared.network.AppProxyManager
import com.metrolist.shared.network.isIpLiteral
import com.metrolist.shared.network.sharedOkHttpClient
import com.metrolist.shared.settings.AppProxyType
import com.metrolist.shared.settings.Settings
import com.metrolist.shared.utils.OsUtil
import com.sun.jna.platform.win32.Kernel32
import okhttp3.Credentials
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArraySet
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import kotlin.concurrent.thread

private const val WEBVIEW2_ARGS_ENV = "WEBVIEW2_ADDITIONAL_BROWSER_ARGUMENTS"
private const val RELAY_CONNECT_TIMEOUT_MS = 15_000
private const val RELAY_HANDSHAKE_TIMEOUT_MS = 15_000
private const val MAX_HTTP_HEADER_BYTES = 16 * 1024

internal object DesktopProxy {
    private val initialWebView2Args: String? by lazy {
        System.getenv(WEBVIEW2_ARGS_ENV)?.takeIf(String::isNotBlank)
    }

    fun configFromSettings(settings: Settings = Settings.shared): AppProxyConfig =
        AppProxyConfig(
            enabled = settings.windowsProxyEnabled,
            type = settings.windowsProxyType,
            host = settings.windowsProxyHost,
            port = settings.windowsProxyPort,
            username = settings.windowsProxyUsername,
            password = settings.windowsProxyPassword,
        )

    fun applyFromSettings(settings: Settings = Settings.shared) {
        if (!OsUtil.isWindows) return
        val config = configFromSettings(settings)
        AppProxyManager.update(config)
        syncWebView2Environment(config)
    }

    fun buildHelperProxyServerUrl(config: AppProxyConfig): String? {
        if (!config.isActive) return null
        val scheme =
            when (config.type) {
                AppProxyType.HTTP -> "http"
                AppProxyType.HTTPS -> "https"
                AppProxyType.SOCKS5 -> "socks5"
            }
        val formattedHost =
            if (config.normalizedHost.contains(':')) "[${config.normalizedHost}]" else config.normalizedHost
        return "$scheme://$formattedHost:${config.port}"
    }

    fun helperNeedsLoopbackRelay(config: AppProxyConfig): Boolean =
        config.isActive &&
            (config.type == AppProxyType.HTTPS || config.username.isNotEmpty() || config.password.isNotEmpty())

    private fun syncWebView2Environment(config: AppProxyConfig) {
        val baseArgs = initialWebView2Args
        val proxyFlag =
            if (config.isActive && config.type != AppProxyType.HTTPS && config.username.isEmpty() && config.password.isEmpty()) {
                buildHelperProxyServerUrl(config)?.let { "--proxy-server=$it" }
            } else {
                null
            }
        val nextValue = listOfNotNull(baseArgs, proxyFlag).joinToString(" ").ifBlank { null }
        runCatching { Kernel32.INSTANCE.SetEnvironmentVariable(WEBVIEW2_ARGS_ENV, nextValue) }
    }
}

/**
 * Localhost-only HTTP CONNECT relay used by Windows WebView2 login windows when the configured
 * proxy requires authentication, uses HTTPS, or uses authenticated SOCKS5.
 */
internal class LoopbackHttpConnectRelay(
    private val config: AppProxyConfig,
) : Closeable {
    private val server = ServerSocket(0, 16, InetAddress.getLoopbackAddress())
    private val activeSockets = CopyOnWriteArraySet<Socket>()

    @Volatile
    private var closed = false

    val port: Int
        get() = server.localPort

    private val acceptThread =
        thread(name = "desktop-proxy-relay-accept", isDaemon = true) {
            while (!closed) {
                val client = runCatching { server.accept() }.getOrNull() ?: break
                if (client.inetAddress?.isLoopbackAddress != true) {
                    runCatching { client.close() }
                    continue
                }
                activeSockets.add(client)
                thread(name = "desktop-proxy-relay-conn", isDaemon = true) {
                    handleClient(client)
                }
            }
        }

    private fun handleClient(client: Socket) {
        var upstream: Socket? = null
        try {
            client.soTimeout = RELAY_HANDSHAKE_TIMEOUT_MS
            val input = client.getInputStream()
            val output = client.getOutputStream()
            val headerBytes = readHttpHeaderBlock(input) ?: return
            val headerText = headerBytes.toString(StandardCharsets.ISO_8859_1)
            val lines = headerText.split("\r\n")
            val requestLine = lines.firstOrNull()?.trim().orEmpty()
            val parts = requestLine.split(' ')
            if (parts.size < 3) {
                writeHttpError(output, 400, "Bad Request")
                return
            }
            val method = parts[0].uppercase()
            val target = parts[1]
            if (method == "CONNECT") {
                val (targetHost, targetPort) =
                    parseConnectTarget(target) ?: run {
                        writeHttpError(output, 400, "Bad Request")
                        return
                    }
                upstream = openUpstreamTunnel(targetHost, targetPort)
                activeSockets.add(upstream)
                client.soTimeout = 0
                upstream.soTimeout = 0
                output.write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray(StandardCharsets.ISO_8859_1))
                output.flush()
                pumpBidirectional(client, upstream)
            } else if (method == "GET" || method == "HEAD") {
                forwardPlainHttp(method, target, lines.drop(1), output)
            } else {
                writeHttpError(output, 405, "Method Not Allowed")
            }
        } catch (_: Exception) {
            runCatching {
                writeHttpError(client.getOutputStream(), 502, "Bad Gateway")
            }
        } finally {
            activeSockets.remove(client)
            runCatching { client.close() }
            upstream?.let {
                activeSockets.remove(it)
                runCatching { it.close() }
            }
        }
    }

    private fun openUpstreamTunnel(
        targetHost: String,
        targetPort: Int,
    ): Socket {
        val proxySocket = connectToProxySocket()
        try {
            proxySocket.soTimeout = RELAY_HANDSHAKE_TIMEOUT_MS
            when (config.type) {
                AppProxyType.HTTP, AppProxyType.HTTPS -> {
                    val request =
                        buildString {
                            append("CONNECT ")
                            append(targetHost)
                            append(':')
                            append(targetPort)
                            append(" HTTP/1.1\r\n")
                            append("Host: ")
                            append(targetHost)
                            append(':')
                            append(targetPort)
                            append("\r\n")
                            if (config.username.isNotEmpty() || config.password.isNotEmpty()) {
                                val cred = Credentials.basic(config.username, config.password, StandardCharsets.UTF_8)
                                append("Proxy-Authorization: ")
                                append(cred)
                                append("\r\n")
                            }
                            append("\r\n")
                        }
                    val out = proxySocket.getOutputStream()
                    out.write(request.toByteArray(StandardCharsets.ISO_8859_1))
                    out.flush()
                    val responseBytes =
                        readHttpHeaderBlock(proxySocket.getInputStream())
                            ?: throw IOException("Proxy closed connection during CONNECT")
                    val statusLine =
                        responseBytes
                            .toString(StandardCharsets.ISO_8859_1)
                            .lineSequence()
                            .firstOrNull()
                            .orEmpty()
                    val code = statusLine.split(' ').getOrNull(1)?.toIntOrNull()
                    if (code !in 200..299) {
                        throw IOException("Proxy CONNECT failed with status ${code ?: -1}")
                    }
                }

                AppProxyType.SOCKS5 -> {
                    performSocks5Connect(proxySocket, targetHost, targetPort)
                }
            }
            return proxySocket
        } catch (error: Exception) {
            runCatching { proxySocket.close() }
            throw error
        }
    }

    private fun connectToProxySocket(): Socket {
        val plain = Socket()
        plain.connect(InetSocketAddress(config.normalizedHost, config.port), RELAY_CONNECT_TIMEOUT_MS)
        if (config.type != AppProxyType.HTTPS) return plain
        val sslFactory = SSLSocketFactory.getDefault() as SSLSocketFactory
        val sslSocket = sslFactory.createSocket(plain, config.normalizedHost, config.port, true) as SSLSocket
        val params = sslSocket.sslParameters
        params.endpointIdentificationAlgorithm = "HTTPS"
        if (!isIpLiteral(config.normalizedHost)) {
            params.serverNames = listOf(SNIHostName(config.normalizedHost))
        }
        sslSocket.sslParameters = params
        sslSocket.soTimeout = RELAY_HANDSHAKE_TIMEOUT_MS
        sslSocket.startHandshake()
        return sslSocket
    }

    private fun performSocks5Connect(
        socket: Socket,
        targetHost: String,
        targetPort: Int,
    ) {
        val input = socket.getInputStream()
        val output = socket.getOutputStream()
        val hasAuth = config.username.isNotEmpty() || config.password.isNotEmpty()
        if (hasAuth) {
            output.write(byteArrayOf(0x05, 0x02, 0x00, 0x02))
        } else {
            output.write(byteArrayOf(0x05, 0x01, 0x00))
        }
        output.flush()
        val greeting = readExactBytes(input, 2)
        if (greeting[0].toInt() != 0x05) throw IOException("Invalid SOCKS5 version")
        when (greeting[1].toInt() and 0xff) {
            0x00 -> {
                Unit
            }

            0x02 -> {
                if (!hasAuth) throw IOException("SOCKS5 proxy requires authentication")
                val userBytes = config.username.toByteArray(StandardCharsets.UTF_8)
                val passBytes = config.password.toByteArray(StandardCharsets.UTF_8)
                if (userBytes.size > 255 || passBytes.size > 255) throw IOException("SOCKS5 credentials too long")
                val authPacket = ByteArray(3 + userBytes.size + passBytes.size)
                authPacket[0] = 0x01
                authPacket[1] = userBytes.size.toByte()
                userBytes.copyInto(authPacket, 2)
                authPacket[2 + userBytes.size] = passBytes.size.toByte()
                passBytes.copyInto(authPacket, 3 + userBytes.size)
                output.write(authPacket)
                output.flush()
                val authReply = readExactBytes(input, 2)
                if (authReply[1].toInt() != 0x00) throw IOException("SOCKS5 authentication failed")
            }

            else -> {
                throw IOException("SOCKS5 authentication method rejected")
            }
        }

        val hostBytes = targetHost.toByteArray(StandardCharsets.UTF_8)
        if (hostBytes.size > 255) throw IOException("Target host name too long")
        val request = ByteArray(7 + hostBytes.size)
        request[0] = 0x05
        request[1] = 0x01
        request[2] = 0x00
        request[3] = 0x03
        request[4] = hostBytes.size.toByte()
        hostBytes.copyInto(request, 5)
        request[5 + hostBytes.size] = ((targetPort ushr 8) and 0xff).toByte()
        request[6 + hostBytes.size] = (targetPort and 0xff).toByte()
        output.write(request)
        output.flush()

        val replyHeader = readExactBytes(input, 4)
        if (replyHeader[0].toInt() != 0x05 || replyHeader[1].toInt() != 0x00) {
            throw IOException("SOCKS5 connect failed (${replyHeader[1].toInt() and 0xff})")
        }
        when (replyHeader[3].toInt() and 0xff) {
            0x01 -> {
                readExactBytes(input, 4 + 2)
            }

            0x03 -> {
                val len = readExactBytes(input, 1)[0].toInt() and 0xff
                readExactBytes(input, len + 2)
            }

            0x04 -> {
                readExactBytes(input, 16 + 2)
            }

            else -> {
                throw IOException("Unknown SOCKS5 address type")
            }
        }
    }

    private fun forwardPlainHttp(
        method: String,
        target: String,
        headerLines: List<String>,
        output: OutputStream,
    ) {
        if (!target.startsWith("http://", ignoreCase = true)) {
            writeHttpError(output, 400, "Bad Request")
            return
        }
        val builder = Request.Builder().url(target).method(method, null)
        for (line in headerLines) {
            if (line.isBlank()) break
            val idx = line.indexOf(':')
            if (idx <= 0) continue
            val name = line.substring(0, idx).trim()
            val value = line.substring(idx + 1).trim()
            if (name.equals("Proxy-Connection", ignoreCase = true) ||
                name.equals("Proxy-Authorization", ignoreCase = true) ||
                name.equals("Connection", ignoreCase = true)
            ) {
                continue
            }
            builder.addHeader(name, value)
        }
        sharedOkHttpClient.newCall(builder.build()).execute().use { response ->
            val statusLine = "HTTP/1.1 ${response.code} ${response.message.ifEmpty { "OK" }}\r\n"
            output.write(statusLine.toByteArray(StandardCharsets.ISO_8859_1))
            val bodyBytes = response.body.bytes()
            for (i in 0 until response.headers.size) {
                val name = response.headers.name(i)
                if (name.equals("Transfer-Encoding", ignoreCase = true) ||
                    name.equals("Content-Length", ignoreCase = true) ||
                    name.equals("Connection", ignoreCase = true)
                ) {
                    continue
                }
                output.write("$name: ${response.headers.value(i)}\r\n".toByteArray(StandardCharsets.ISO_8859_1))
            }
            output.write("Content-Length: ${bodyBytes.size}\r\nConnection: close\r\n\r\n".toByteArray(StandardCharsets.ISO_8859_1))
            if (method != "HEAD" && bodyBytes.isNotEmpty()) {
                output.write(bodyBytes)
            }
            output.flush()
        }
    }

    private fun pumpBidirectional(
        client: Socket,
        upstream: Socket,
    ) {
        val forward =
            thread(name = "desktop-proxy-relay-up", isDaemon = true) {
                runCatching { client.getInputStream().copyTo(upstream.getOutputStream()) }
                runCatching { upstream.shutdownOutput() }
            }
        runCatching { upstream.getInputStream().copyTo(client.getOutputStream()) }
        runCatching { client.shutdownOutput() }
        runCatching { forward.join(2_000L) }
    }

    override fun close() {
        closed = true
        runCatching { server.close() }
        activeSockets.forEach { socket -> runCatching { socket.close() } }
        activeSockets.clear()
        acceptThread.interrupt()
    }
}

private fun parseConnectTarget(authority: String): Pair<String, Int>? {
    val trimmed = authority.trim()
    val host: String
    val portString: String
    if (trimmed.startsWith('[')) {
        val close = trimmed.indexOf(']')
        if (close <= 1 || close + 2 > trimmed.length || trimmed[close + 1] != ':') return null
        host = trimmed.substring(1, close)
        portString = trimmed.substring(close + 2)
    } else {
        val colon = trimmed.lastIndexOf(':')
        if (colon <= 0 || colon + 1 >= trimmed.length) return null
        host = trimmed.substring(0, colon)
        portString = trimmed.substring(colon + 1)
    }
    val port = portString.toIntOrNull() ?: return null
    if (port !in 1..65535 || host.isBlank()) return null
    return host to port
}

private fun readHttpHeaderBlock(input: InputStream): ByteArray? {
    val buffer = ByteArrayOutputStream()
    var state = 0
    while (buffer.size() < MAX_HTTP_HEADER_BYTES) {
        val b = input.read()
        if (b < 0) return if (buffer.size() == 0) null else throw EOFException("Unexpected EOF in HTTP header")
        buffer.write(b)
        state =
            when {
                b == '\r'.code && (state == 0 || state == 2) -> state + 1
                b == '\n'.code && state == 1 -> 2
                b == '\n'.code && state == 3 -> return buffer.toByteArray()
                else -> 0
            }
    }
    throw IOException("HTTP header exceeded limit")
}

private fun readExactBytes(
    input: InputStream,
    count: Int,
): ByteArray {
    val out = ByteArray(count)
    var offset = 0
    while (offset < count) {
        val read = input.read(out, offset, count - offset)
        if (read < 0) throw EOFException("Unexpected EOF reading $count bytes")
        offset += read
    }
    return out
}

private fun writeHttpError(
    output: OutputStream,
    code: Int,
    reason: String,
) {
    val body = "$code $reason\r\n"
    val headers =
        "HTTP/1.1 $code $reason\r\n" +
            "Content-Length: ${body.length}\r\n" +
            "Connection: close\r\n\r\n" +
            body
    output.write(headers.toByteArray(StandardCharsets.ISO_8859_1))
    output.flush()
}
