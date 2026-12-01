/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.shared.network

import com.metrolist.shared.settings.AppProxyType
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketAddress
import java.net.URI
import java.net.UnknownHostException
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class AppProxyTest {
    @Test
    fun bypassesLoopbackAndPrivateHostsWhenActive() {
        val config =
            AppProxyConfig(
                enabled = true,
                type = AppProxyType.HTTP,
                host = "127.0.0.1",
                port = 7890,
            )
        val selector = AppProxyManager.createProxySelector(configProvider = { config })

        assertEquals(listOf(Proxy.NO_PROXY), selector.select(URI("http://127.0.0.1:4416/get_pot")))
        assertEquals(listOf(Proxy.NO_PROXY), selector.select(URI("http://localhost:8080/test")))
        assertEquals(listOf(Proxy.NO_PROXY), selector.select(URI("http://[::1]:4416/get_pot")))
        assertEquals(listOf(Proxy.NO_PROXY), selector.select(URI("http://192.168.1.50:8080/dlna")))
        assertEquals(listOf(Proxy.NO_PROXY), selector.select(URI("http://10.0.0.5:8080/cast")))
        assertEquals(listOf(Proxy.NO_PROXY), selector.select(URI("http://speaker.local:8080/info")))

        val selected = selector.select(URI("https://music.youtube.com/"))
        assertEquals(1, selected.size)
        assertEquals(Proxy.Type.HTTP, selected.single().type())
        val address = selected.single().address() as InetSocketAddress
        assertEquals("127.0.0.1", address.hostString)
        assertEquals(7890, address.port)
    }

    @Test
    fun delegatesToSystemSelectorWhenDisabled() {
        val systemProxy = Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved("system.proxy.test", 3128))
        val systemSelector =
            object : ProxySelector() {
                override fun select(uri: URI?): List<Proxy> = listOf(systemProxy)

                override fun connectFailed(
                    uri: URI?,
                    sa: SocketAddress?,
                    ioe: IOException?,
                ) = Unit
            }
        val selector =
            AppProxyManager.createProxySelector(
                configProvider = { AppProxyConfig(enabled = false, host = "127.0.0.1", port = 7890) },
                systemSelectorProvider = { systemSelector },
            )
        assertEquals(listOf(systemProxy), selector.select(URI("https://music.youtube.com/")))
    }

    @Test
    fun artworkDnsAllowsActiveLocalProxyHostOnly() {
        val previous = AppProxyManager.currentConfig()
        try {
            AppProxyManager.update(
                AppProxyConfig(enabled = true, type = AppProxyType.HTTP, host = "127.0.0.1", port = 7890),
            )
            assertTrue(PublicArtworkDns.lookup("127.0.0.1").isNotEmpty())
            assertFailsWith<UnknownHostException> {
                PublicArtworkDns.lookup("192.168.1.10")
            }
        } finally {
            AppProxyManager.update(previous)
        }
    }

    @Test
    fun httpProxyRoutesRequestsWithProxyAuthentication() {
        val expectedAuth =
            "Basic " + Base64.getEncoder().encodeToString("alice:s3cr3t".toByteArray(StandardCharsets.UTF_8))
        var seenProxyAuth: String? = null
        var seenRequestLine: String? = null

        ServerSocket(0, 8, InetAddress.getLoopbackAddress()).use { server ->
            val worker =
                thread(isDaemon = true) {
                    repeat(2) {
                        val socket = runCatching { server.accept() }.getOrNull() ?: return@thread
                        socket.use { client ->
                            val headers = readHttpBlock(client.getInputStream())
                            val lines = headers.split("\r\n")
                            seenRequestLine = lines.firstOrNull()
                            val authHeader =
                                lines
                                    .firstOrNull { it.startsWith("Proxy-Authorization:", ignoreCase = true) }
                                    ?.substringAfter(':')
                                    ?.trim()
                            val out = client.getOutputStream()
                            if (authHeader == null) {
                                out.write(
                                    (
                                        "HTTP/1.1 407 Proxy Authentication Required\r\n" +
                                            "Proxy-Authenticate: Basic realm=\"Proxy\"\r\n" +
                                            "Content-Length: 0\r\n\r\n"
                                    ).toByteArray(StandardCharsets.ISO_8859_1),
                                )
                            } else {
                                seenProxyAuth = authHeader
                                val body = "proxied-ok"
                                out.write(
                                    (
                                        "HTTP/1.1 200 OK\r\n" +
                                            "Content-Length: ${body.length}\r\n" +
                                            "Connection: close\r\n\r\n" +
                                            body
                                    ).toByteArray(StandardCharsets.ISO_8859_1),
                                )
                            }
                            out.flush()
                        }
                    }
                }

            val config =
                AppProxyConfig(
                    enabled = true,
                    type = AppProxyType.HTTP,
                    host = "127.0.0.1",
                    port = server.localPort,
                    username = "alice",
                    password = "s3cr3t",
                )
            val client =
                OkHttpClient
                    .Builder()
                    .proxySelector(AppProxyManager.createProxySelector(configProvider = { config }))
                    .proxyAuthenticator(AppProxyManager.createProxyAuthenticator(configProvider = { config }))
                    .connectTimeout(5, TimeUnit.SECONDS)
                    .readTimeout(5, TimeUnit.SECONDS)
                    .build()

            val request = Request.Builder().url("http://example.com/hello").build()
            client.newCall(request).execute().use { response ->
                assertEquals(200, response.code)
                assertEquals("proxied-ok", response.body.string())
            }
            worker.join(3_000L)
            assertEquals(expectedAuth, seenProxyAuth)
            assertTrue(seenRequestLine?.contains("http://example.com/hello") == true)
        }
    }

    @Test
    fun socks5ProxyRoutesRequestsWithUsernamePasswordAuthentication() {
        val previous = AppProxyManager.currentConfig()
        ServerSocket(0, 8, InetAddress.getLoopbackAddress()).use { targetServer ->
            val targetWorker =
                thread(isDaemon = true) {
                    targetServer.accept().use { socket ->
                        readHttpBlock(socket.getInputStream())
                        val body = "socks5-ok"
                        val out = socket.getOutputStream()
                        out.write(
                            (
                                "HTTP/1.1 200 OK\r\n" +
                                    "Content-Length: ${body.length}\r\n" +
                                    "Connection: close\r\n\r\n" +
                                    body
                            ).toByteArray(StandardCharsets.ISO_8859_1),
                        )
                        out.flush()
                    }
                }

            var negotiatedAuthUser: String? = null
            var negotiatedAuthPass: String? = null
            ServerSocket(0, 8, InetAddress.getLoopbackAddress()).use { socksServer ->
                val socksWorker =
                    thread(isDaemon = true) {
                        socksServer.accept().use { client ->
                            val input = client.getInputStream()
                            val output = client.getOutputStream()
                            val version = input.read()
                            val nMethods = input.read()
                            val methods = input.readNBytes(nMethods)
                            assertEquals(0x05, version)
                            assertTrue(methods.contains(0x02.toByte()))
                            output.write(byteArrayOf(0x05, 0x02))
                            output.flush()

                            val authVer = input.read()
                            val uLen = input.read()
                            negotiatedAuthUser = input.readNBytes(uLen).decodeToString()
                            val pLen = input.read()
                            negotiatedAuthPass = input.readNBytes(pLen).decodeToString()
                            assertEquals(0x01, authVer)
                            output.write(byteArrayOf(0x01, 0x00))
                            output.flush()

                            val reqHeader = input.readNBytes(4)
                            assertEquals(0x05.toByte(), reqHeader[0])
                            assertEquals(0x01.toByte(), reqHeader[1])
                            when (reqHeader[3].toInt() and 0xff) {
                                0x01 -> input.readNBytes(4)
                                0x03 -> input.readNBytes(input.read())
                                0x04 -> input.readNBytes(16)
                            }
                            input.readNBytes(2)

                            Socket(InetAddress.getLoopbackAddress(), targetServer.localPort).use { upstream ->
                                output.write(byteArrayOf(0x05, 0x00, 0x00, 0x01, 127, 0, 0, 1, 0, 0))
                                output.flush()
                                val t = thread(isDaemon = true) { runCatching { input.copyTo(upstream.getOutputStream()) } }
                                runCatching { upstream.getInputStream().copyTo(output) }
                                t.join(2_000L)
                            }
                        }
                    }

                try {
                    val config =
                        AppProxyConfig(
                            enabled = true,
                            type = AppProxyType.SOCKS5,
                            host = "127.0.0.1",
                            port = socksServer.localPort,
                            username = "bob",
                            password = "pw",
                        )
                    AppProxyManager.update(config)
                    val client =
                        OkHttpClient
                            .Builder()
                            .proxySelector(AppProxyManager.proxySelector)
                            .connectTimeout(5, TimeUnit.SECONDS)
                            .readTimeout(5, TimeUnit.SECONDS)
                            .build()

                    val request = Request.Builder().url("http://example.com/socks").build()
                    client.newCall(request).execute().use { response ->
                        assertEquals(200, response.code)
                        assertEquals("socks5-ok", response.body.string())
                    }
                    socksWorker.join(3_000L)
                    targetWorker.join(3_000L)
                    assertEquals("bob", negotiatedAuthUser)
                    assertEquals("pw", negotiatedAuthPass)
                } finally {
                    AppProxyManager.update(previous)
                }
            }
        }
    }

    private fun readHttpBlock(input: InputStream): String {
        val out = ByteArrayOutputStream()
        var state = 0
        while (true) {
            val b = input.read()
            if (b < 0) break
            out.write(b)
            state =
                when {
                    b == '\r'.code && (state == 0 || state == 2) -> state + 1
                    b == '\n'.code && state == 1 -> 2
                    b == '\n'.code && state == 3 -> return out.toByteArray().decodeToString()
                    else -> 0
                }
        }
        return out.toByteArray().decodeToString()
    }
}
