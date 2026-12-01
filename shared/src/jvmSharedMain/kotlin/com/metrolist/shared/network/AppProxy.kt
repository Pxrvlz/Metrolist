/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.shared.network

import com.metrolist.shared.settings.AppProxyType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Authenticator
import okhttp3.ConnectionPool
import okhttp3.Credentials
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.Route
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.PasswordAuthentication
import java.net.Proxy
import java.net.ProxySelector
import java.net.Socket
import java.net.SocketAddress
import java.net.URI
import java.nio.channels.SocketChannel
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.SocketFactory
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import java.net.Authenticator as JavaAuthenticator

private const val MAX_TRACE_RESPONSE_BYTES = 8 * 1024
private const val TEST_CONNECT_TIMEOUT_SECONDS = 10L
private const val TEST_CALL_TIMEOUT_SECONDS = 15L

data class AppProxyConfig(
    val enabled: Boolean = false,
    val type: AppProxyType = AppProxyType.HTTP,
    val host: String = "",
    val port: Int = 0,
    val username: String = "",
    val password: String = "",
) {
    val normalizedHost: String
        get() = normalizeProxyHost(host)

    val isValid: Boolean
        get() = normalizedHost.isNotEmpty() && isValidProxyPort(port)

    val isActive: Boolean
        get() = enabled && isValid
}

data class AppProxyTestResult(
    val success: Boolean,
    val statusCode: Int? = null,
    val latencyMs: Long? = null,
    val exitIp: String? = null,
    val countryCode: String? = null,
    val error: String? = null,
)

fun normalizeProxyHost(raw: String): String {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return ""
    val unbracketed =
        if (trimmed.startsWith('[') && trimmed.endsWith(']')) {
            trimmed.substring(1, trimmed.length - 1).trim()
        } else {
            trimmed
        }
    if (unbracketed.isEmpty()) return ""
    if (unbracketed.any { it.isWhitespace() || it in charArrayOf('/', '?', '#', '@', '\\') || it.code < 0x20 }) {
        return ""
    }
    val colonCount = unbracketed.count { it == ':' }
    if (colonCount == 1) return ""
    if (colonCount >= 2 && !isIpv6Literal(unbracketed)) return ""
    return unbracketed
}

fun isValidProxyPort(port: Int): Boolean = port in 1..65535

internal fun shouldBypassProxy(rawHost: String?): Boolean {
    val host =
        rawHost
            ?.trim()
            ?.removePrefix("[")
            ?.removeSuffix("]")
            ?.substringBefore('%')
            ?.trimEnd('.')
            ?.lowercase()
            ?: return false
    if (host.isEmpty()) return false
    if (host == "localhost" || host == "localhost.localdomain" || host.endsWith(".local")) return true

    parseIpv4Bytes(host)?.let { bytes ->
        return isLocalOrPrivateIpv4(bytes)
    }
    if (isIpv6Literal(host)) {
        val address = runCatching { InetAddress.getByName(host) }.getOrNull() ?: return false
        return isLocalOrPrivateAddress(address)
    }
    return false
}

internal fun isIpLiteral(host: String): Boolean {
    val cleaned =
        host
            .trim()
            .removePrefix("[")
            .removeSuffix("]")
            .substringBefore('%')
    return parseIpv4Bytes(cleaned) != null || isIpv6Literal(cleaned)
}

private fun parseIpv4Bytes(host: String): IntArray? {
    val parts = host.split('.')
    if (parts.size != 4) return null
    val bytes = IntArray(4)
    for (i in 0..3) {
        val part = parts[i]
        if (part.isEmpty() || part.length > 3 || !part.all(Char::isDigit)) return null
        val value = part.toIntOrNull() ?: return null
        if (value !in 0..255) return null
        bytes[i] = value
    }
    return bytes
}

private fun isLocalOrPrivateIpv4(bytes: IntArray): Boolean =
    bytes[0] == 0 ||
        bytes[0] == 10 ||
        bytes[0] == 127 ||
        bytes[0] >= 224 ||
        (bytes[0] == 169 && bytes[1] == 254) ||
        (bytes[0] == 172 && bytes[1] in 16..31) ||
        (bytes[0] == 192 && bytes[1] == 168)

private fun isIpv6Literal(host: String): Boolean {
    if (!host.contains(':')) return false
    if (host.any { ch -> ch !in '0'..'9' && ch !in 'a'..'f' && ch !in 'A'..'F' && ch != ':' && ch != '.' }) {
        return false
    }
    val ipv4SuffixIndex = host.lastIndexOf(':')
    if (host.contains('.') && ipv4SuffixIndex >= 0) {
        val suffix = host.substring(ipv4SuffixIndex + 1)
        if (parseIpv4Bytes(suffix) == null) return false
    }
    return true
}

private fun isLocalOrPrivateAddress(address: InetAddress): Boolean {
    if (address.isAnyLocalAddress ||
        address.isLoopbackAddress ||
        address.isLinkLocalAddress ||
        address.isSiteLocalAddress ||
        address.isMulticastAddress
    ) {
        return true
    }
    val raw = address.address
    if (raw.size == 4) {
        return isLocalOrPrivateIpv4(IntArray(4) { i -> raw[i].toInt() and 0xff })
    }
    if (raw.size == 16) {
        val first = raw[0].toInt() and 0xff
        // fc00::/7 (unique local IPv6)
        if ((first and 0xfe) == 0xfc) return true
    }
    return false
}

object AppProxyManager {
    @Volatile
    private var activeConfig = AppProxyConfig()

    @Volatile
    private var testSocksOverride: AppProxyConfig? = null

    @Volatile
    private var onConfigChanged: (() -> Unit)? = null

    private val socksAuthenticatorInstalled = AtomicBoolean(false)

    val proxySelector: ProxySelector = createProxySelector()
    val proxyAuthenticator: Authenticator = createProxyAuthenticator()
    val socketFactory: SocketFactory = createSocketFactory()

    fun currentConfig(): AppProxyConfig = activeConfig

    fun setOnConfigChangedListener(listener: (() -> Unit)?) {
        onConfigChanged = listener
    }

    fun update(config: AppProxyConfig) {
        val sanitized =
            config.copy(
                host = normalizeProxyHost(config.host).ifEmpty { config.host.trim() },
            )
        val previous = activeConfig
        activeConfig = sanitized
        if (sanitized.isActive && sanitized.type == AppProxyType.SOCKS5 &&
            (sanitized.username.isNotEmpty() || sanitized.password.isNotEmpty())
        ) {
            ensureSocksAuthenticatorInstalled()
        }
        if (previous != sanitized) {
            sharedOkHttpClient.connectionPool.evictAll()
            onConfigChanged?.invoke()
        }
    }

    fun fingerprint(): String {
        val config = activeConfig
        if (!config.isActive) return ""
        return "app:${config.type.name}:${config.normalizedHost}:${config.port}"
    }

    fun isActiveProxyHost(hostname: String): Boolean {
        val config = activeConfig
        if (!config.isActive) return false
        val normalizedTarget = normalizeProxyHost(hostname)
        return normalizedTarget.isNotEmpty() && normalizedTarget.equals(config.normalizedHost, ignoreCase = true)
    }

    internal fun createProxySelector(
        configProvider: () -> AppProxyConfig = ::currentConfig,
        systemSelectorProvider: () -> ProxySelector? = { ProxySelector.getDefault() },
    ): ProxySelector =
        object : ProxySelector() {
            override fun select(uri: URI?): List<Proxy> {
                val config = configProvider().takeIf { it.isActive }
                if (config == null) {
                    return runCatching {
                        systemSelectorProvider()?.select(uri)?.takeIf { it.isNotEmpty() }
                    }.getOrNull() ?: listOf(Proxy.NO_PROXY)
                }
                if (shouldBypassProxy(uri?.host)) {
                    return listOf(Proxy.NO_PROXY)
                }
                val proxyType =
                    when (config.type) {
                        AppProxyType.HTTP, AppProxyType.HTTPS -> Proxy.Type.HTTP
                        AppProxyType.SOCKS5 -> Proxy.Type.SOCKS
                    }
                val address = InetSocketAddress.createUnresolved(config.normalizedHost, config.port)
                return listOf(Proxy(proxyType, address))
            }

            override fun connectFailed(
                uri: URI?,
                sa: SocketAddress?,
                ioe: IOException?,
            ) {
                if (!configProvider().isActive) {
                    runCatching { systemSelectorProvider()?.connectFailed(uri, sa, ioe) }
                }
            }
        }

    internal fun createProxyAuthenticator(configProvider: () -> AppProxyConfig = ::currentConfig): Authenticator =
        Authenticator { _: Route?, response: Response ->
            if (response.code != 407) return@Authenticator null
            val config = configProvider().takeIf { it.isActive } ?: return@Authenticator null
            if (config.username.isEmpty() && config.password.isEmpty()) return@Authenticator null
            if (response.request.header("Proxy-Authorization") != null) return@Authenticator null
            val credential = Credentials.basic(config.username, config.password, StandardCharsets.UTF_8)
            response.request
                .newBuilder()
                .header("Proxy-Authorization", credential)
                .build()
        }

    internal fun createSocketFactory(configProvider: () -> AppProxyConfig = ::currentConfig): SocketFactory =
        object : SocketFactory() {
            private val defaultFactory = getDefault()

            override fun createSocket(): Socket {
                val config = configProvider()
                if (config.isActive && config.type == AppProxyType.HTTPS) {
                    return ProxyTlsSocket(defaultFactory.createSocket(), configProvider)
                }
                return defaultFactory.createSocket()
            }

            override fun createSocket(
                host: String?,
                port: Int,
            ): Socket = defaultFactory.createSocket(host, port)

            override fun createSocket(
                host: String?,
                port: Int,
                localHost: InetAddress?,
                localPort: Int,
            ): Socket = defaultFactory.createSocket(host, port, localHost, localPort)

            override fun createSocket(
                host: InetAddress?,
                port: Int,
            ): Socket = defaultFactory.createSocket(host, port)

            override fun createSocket(
                address: InetAddress?,
                port: Int,
                localAddress: InetAddress?,
                localPort: Int,
            ): Socket = defaultFactory.createSocket(address, port, localAddress, localPort)
        }

    private fun ensureSocksAuthenticatorInstalled() {
        if (!socksAuthenticatorInstalled.compareAndSet(false, true)) return
        JavaAuthenticator.setDefault(
            object : JavaAuthenticator() {
                override fun getPasswordAuthentication(): PasswordAuthentication? {
                    val isProxyRequest =
                        requestorType == RequestorType.PROXY ||
                            requestingProtocol.equals("SOCKS5", ignoreCase = true)
                    if (!isProxyRequest) return null
                    val config =
                        (testSocksOverride ?: activeConfig)
                            .takeIf { it.isActive && it.type == AppProxyType.SOCKS5 }
                            ?: return null
                    if (config.username.isEmpty() && config.password.isEmpty()) return null
                    return PasswordAuthentication(config.username, config.password.toCharArray())
                }
            },
        )
    }

    suspend fun testConnection(config: AppProxyConfig): AppProxyTestResult =
        withContext(Dispatchers.IO) {
            if (config.enabled && !config.isValid) {
                return@withContext AppProxyTestResult(
                    success = false,
                    error = "Invalid proxy host or port",
                )
            }
            val needsSocksAuth =
                config.isActive &&
                    config.type == AppProxyType.SOCKS5 &&
                    (config.username.isNotEmpty() || config.password.isNotEmpty())
            if (needsSocksAuth) {
                ensureSocksAuthenticatorInstalled()
                testSocksOverride = config
            }
            val pool = ConnectionPool(2, 10, TimeUnit.SECONDS)
            try {
                val client =
                    sharedOkHttpClient
                        .newBuilder()
                        .connectionPool(pool)
                        .proxySelector(createProxySelector(configProvider = { config }))
                        .proxyAuthenticator(createProxyAuthenticator(configProvider = { config }))
                        .socketFactory(createSocketFactory(configProvider = { config }))
                        .connectTimeout(TEST_CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                        .readTimeout(TEST_CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                        .writeTimeout(TEST_CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                        .callTimeout(TEST_CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                        .build()

                val startNs = System.nanoTime()
                val ytStatus = checkYouTubeReachability(client)
                val latencyMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs).coerceAtLeast(1L)
                val trace = fetchTraceInfo(client)
                AppProxyTestResult(
                    success = ytStatus in 200..399,
                    statusCode = ytStatus,
                    latencyMs = latencyMs,
                    exitIp = trace?.first,
                    countryCode = trace?.second,
                )
            } catch (error: Exception) {
                AppProxyTestResult(
                    success = false,
                    error = error.message?.take(240) ?: error::class.simpleName.orEmpty(),
                )
            } finally {
                if (needsSocksAuth) testSocksOverride = null
                pool.evictAll()
            }
        }

    private fun checkYouTubeReachability(client: OkHttpClient): Int {
        val headRequest =
            Request
                .Builder()
                .url("https://music.youtube.com/")
                .head()
                .build()
        client.newCall(headRequest).execute().use { response ->
            if (response.code != 405) return response.code
        }
        val getRequest =
            Request
                .Builder()
                .url("https://music.youtube.com/")
                .header("Range", "bytes=0-0")
                .get()
                .build()
        return client.newCall(getRequest).execute().use { it.code }
    }

    private fun fetchTraceInfo(client: OkHttpClient): Pair<String?, String?>? =
        runCatching {
            val request =
                Request
                    .Builder()
                    .url("https://1.1.1.1/cdn-cgi/trace")
                    .get()
                    .build()
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@use null
                val body = readLimitedUtf8(response.body.byteStream(), MAX_TRACE_RESPONSE_BYTES)
                var ip: String? = null
                var loc: String? = null
                for (line in body.lineSequence()) {
                    when {
                        line.startsWith("ip=") -> ip = line.removePrefix("ip=").trim().takeIf(String::isNotEmpty)
                        line.startsWith("loc=") -> loc = line.removePrefix("loc=").trim().takeIf(String::isNotEmpty)
                    }
                }
                ip to loc
            }
        }.getOrNull()

    private fun readLimitedUtf8(
        input: InputStream,
        limit: Int,
    ): String {
        val buffer = ByteArray(limit)
        var offset = 0
        while (offset < limit) {
            val read = input.read(buffer, offset, limit - offset)
            if (read <= 0) break
            offset += read
        }
        return buffer.copyOf(offset).decodeToString()
    }
}

private class ProxyTlsSocket(
    initialSocket: Socket,
    private val configProvider: () -> AppProxyConfig,
) : Socket() {
    @Volatile
    private var delegate: Socket = initialSocket

    override fun connect(endpoint: SocketAddress?) {
        connect(endpoint, 0)
    }

    override fun connect(
        endpoint: SocketAddress?,
        timeout: Int,
    ) {
        val plain = delegate
        plain.connect(endpoint, timeout)
        val config = configProvider()
        val inetEndpoint = endpoint as? InetSocketAddress
        if (config.isActive && config.type == AppProxyType.HTTPS && inetEndpoint != null &&
            inetEndpoint.port == config.port && endpointMatchesHost(inetEndpoint, config.normalizedHost)
        ) {
            val sslFactory = SSLSocketFactory.getDefault() as SSLSocketFactory
            val sslSocket = sslFactory.createSocket(plain, config.normalizedHost, config.port, true) as SSLSocket
            val params = sslSocket.sslParameters
            params.endpointIdentificationAlgorithm = "HTTPS"
            if (!isIpLiteral(config.normalizedHost)) {
                params.serverNames = listOf(SNIHostName(config.normalizedHost))
            }
            sslSocket.sslParameters = params
            sslSocket.soTimeout = plain.soTimeout
            sslSocket.startHandshake()
            delegate = sslSocket
        }
    }

    private fun endpointMatchesHost(
        endpoint: InetSocketAddress,
        proxyHost: String,
    ): Boolean {
        val endpointHost = endpoint.hostString.removePrefix("[").removeSuffix("]")
        return endpointHost.equals(proxyHost, ignoreCase = true) ||
            endpoint.address?.hostAddress?.equals(proxyHost, ignoreCase = true) == true
    }

    override fun bind(bindpoint: SocketAddress?) = delegate.bind(bindpoint)

    override fun getInetAddress(): InetAddress? = delegate.inetAddress

    override fun getLocalAddress(): InetAddress = delegate.localAddress

    override fun getPort(): Int = delegate.port

    override fun getLocalPort(): Int = delegate.localPort

    override fun getRemoteSocketAddress(): SocketAddress? = delegate.remoteSocketAddress

    override fun getLocalSocketAddress(): SocketAddress? = delegate.localSocketAddress

    override fun getChannel(): SocketChannel? = delegate.channel

    override fun getInputStream(): InputStream = delegate.getInputStream()

    override fun getOutputStream(): OutputStream = delegate.getOutputStream()

    override fun setTcpNoDelay(on: Boolean) {
        delegate.tcpNoDelay = on
    }

    override fun getTcpNoDelay(): Boolean = delegate.tcpNoDelay

    override fun setSoLinger(
        on: Boolean,
        linger: Int,
    ) = delegate.setSoLinger(on, linger)

    override fun getSoLinger(): Int = delegate.soLinger

    override fun sendUrgentData(data: Int) = delegate.sendUrgentData(data)

    override fun setOOBInline(on: Boolean) {
        delegate.oobInline = on
    }

    override fun getOOBInline(): Boolean = delegate.oobInline

    override fun setSoTimeout(timeout: Int) {
        delegate.soTimeout = timeout
    }

    override fun getSoTimeout(): Int = delegate.soTimeout

    override fun setSendBufferSize(size: Int) {
        delegate.sendBufferSize = size
    }

    override fun getSendBufferSize(): Int = delegate.sendBufferSize

    override fun setReceiveBufferSize(size: Int) {
        delegate.receiveBufferSize = size
    }

    override fun getReceiveBufferSize(): Int = delegate.receiveBufferSize

    override fun setKeepAlive(on: Boolean) {
        delegate.keepAlive = on
    }

    override fun getKeepAlive(): Boolean = delegate.keepAlive

    override fun setTrafficClass(tc: Int) {
        delegate.trafficClass = tc
    }

    override fun getTrafficClass(): Int = delegate.trafficClass

    override fun setReuseAddress(on: Boolean) {
        delegate.reuseAddress = on
    }

    override fun getReuseAddress(): Boolean = delegate.reuseAddress

    override fun close() = delegate.close()

    override fun shutdownInput() = delegate.shutdownInput()

    override fun shutdownOutput() = delegate.shutdownOutput()

    override fun isConnected(): Boolean = delegate.isConnected

    override fun isBound(): Boolean = delegate.isBound

    override fun isClosed(): Boolean = delegate.isClosed

    override fun isInputShutdown(): Boolean = delegate.isInputShutdown

    override fun isOutputShutdown(): Boolean = delegate.isOutputShutdown

    override fun setPerformancePreferences(
        connectionTime: Int,
        latency: Int,
        bandwidth: Int,
    ) = delegate.setPerformancePreferences(connectionTime, latency, bandwidth)
}
