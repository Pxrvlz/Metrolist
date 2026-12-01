/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.desktop.network

import com.metrolist.shared.network.AppProxyConfig
import com.metrolist.shared.settings.AppProxyType
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.Base64
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DesktopProxyRelayTest {
    @Test
    fun loopbackRelayTunnelsConnectThroughAuthenticatedSocks5WithRemoteDomain() {
        ServerSocket(0, 8, InetAddress.getLoopbackAddress()).use { socksServer ->
            var observedAtyp = -1
            var observedHost = ""
            var observedPort = -1
            val socksWorker =
                thread(isDaemon = true) {
                    socksServer.accept().use { client ->
                        val input = client.getInputStream()
                        val output = client.getOutputStream()
                        assertEquals(0x05, input.read())
                        val nMethods = input.read()
                        input.readNBytes(nMethods)
                        output.write(byteArrayOf(0x05, 0x02))
                        output.flush()

                        assertEquals(0x01, input.read())
                        val user = input.readNBytes(input.read()).decodeToString()
                        val pass = input.readNBytes(input.read()).decodeToString()
                        assertEquals("u1", user)
                        assertEquals("p1", pass)
                        output.write(byteArrayOf(0x01, 0x00))
                        output.flush()

                        val header = input.readNBytes(4)
                        observedAtyp = header[3].toInt() and 0xff
                        if (observedAtyp == 0x03) {
                            observedHost = input.readNBytes(input.read()).decodeToString()
                        }
                        val portBytes = input.readNBytes(2)
                        observedPort = ((portBytes[0].toInt() and 0xff) shl 8) or (portBytes[1].toInt() and 0xff)
                        output.write(byteArrayOf(0x05, 0x00, 0x00, 0x01, 127, 0, 0, 1, 0, 0))
                        output.flush()

                        val payload = input.readNBytes(4)
                        assertEquals("PING", payload.decodeToString())
                        output.write("PONG".toByteArray(StandardCharsets.ISO_8859_1))
                        output.flush()
                    }
                }

            LoopbackHttpConnectRelay(
                AppProxyConfig(
                    enabled = true,
                    type = AppProxyType.SOCKS5,
                    host = "127.0.0.1",
                    port = socksServer.localPort,
                    username = "u1",
                    password = "p1",
                ),
            ).use { relay ->
                Socket(InetAddress.getLoopbackAddress(), relay.port).use { client ->
                    client.soTimeout = 5_000
                    val output = client.getOutputStream()
                    output.write("CONNECT accounts.google.com:443 HTTP/1.1\r\nHost: accounts.google.com:443\r\n\r\n".toByteArray())
                    output.flush()
                    val response = readHttpBlock(client.getInputStream())
                    assertTrue(response.startsWith("HTTP/1.1 200"))
                    output.write("PING".toByteArray(StandardCharsets.ISO_8859_1))
                    output.flush()
                    val reply = client.getInputStream().readNBytes(4)
                    assertEquals("PONG", reply.decodeToString())
                }
            }
            socksWorker.join(3_000L)
            assertEquals(0x03, observedAtyp)
            assertEquals("accounts.google.com", observedHost)
            assertEquals(443, observedPort)
        }
    }

    @Test
    fun loopbackRelayTunnelsConnectThroughAuthenticatedHttpProxy() {
        val expectedAuth = "Basic " + Base64.getEncoder().encodeToString("u2:p2".toByteArray(StandardCharsets.UTF_8))
        var seenAuth: String? = null
        ServerSocket(0, 8, InetAddress.getLoopbackAddress()).use { httpProxy ->
            val proxyWorker =
                thread(isDaemon = true) {
                    httpProxy.accept().use { client ->
                        val header = readHttpBlock(client.getInputStream())
                        seenAuth =
                            header
                                .split("\r\n")
                                .firstOrNull { it.startsWith("Proxy-Authorization:", ignoreCase = true) }
                                ?.substringAfter(':')
                                ?.trim()
                        val output = client.getOutputStream()
                        output.write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray(StandardCharsets.ISO_8859_1))
                        output.flush()
                        val req = client.getInputStream().readNBytes(2)
                        assertEquals("HI", req.decodeToString())
                        output.write("OK".toByteArray(StandardCharsets.ISO_8859_1))
                        output.flush()
                    }
                }

            LoopbackHttpConnectRelay(
                AppProxyConfig(
                    enabled = true,
                    type = AppProxyType.HTTP,
                    host = "127.0.0.1",
                    port = httpProxy.localPort,
                    username = "u2",
                    password = "p2",
                ),
            ).use { relay ->
                Socket(InetAddress.getLoopbackAddress(), relay.port).use { client ->
                    client.soTimeout = 5_000
                    val output = client.getOutputStream()
                    output.write("CONNECT music.youtube.com:443 HTTP/1.1\r\nHost: music.youtube.com:443\r\n\r\n".toByteArray())
                    output.flush()
                    val response = readHttpBlock(client.getInputStream())
                    assertTrue(response.startsWith("HTTP/1.1 200"))
                    output.write("HI".toByteArray(StandardCharsets.ISO_8859_1))
                    output.flush()
                    assertEquals("OK", client.getInputStream().readNBytes(2).decodeToString())
                }
            }
            proxyWorker.join(3_000L)
            assertEquals(expectedAuth, seenAuth)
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
