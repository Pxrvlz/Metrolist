package com.metrolist.desktop.auth

import com.metrolist.desktop.network.DesktopProxy
import com.metrolist.desktop.network.LoopbackHttpConnectRelay
import com.metrolist.shared.network.AppProxyManager
import com.metrolist.shared.utils.OsUtil
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.nio.charset.StandardCharsets
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal suspend fun readWindowsLoginHelperOutput(builder: ProcessBuilder): String =
    withContext(Dispatchers.IO) {
        val config = if (OsUtil.isWindows) AppProxyManager.currentConfig() else null
        var relay: LoopbackHttpConnectRelay? = null
        val proxyServerUrl =
            if (config != null && config.isActive) {
                if (DesktopProxy.helperNeedsLoopbackRelay(config)) {
                    relay = LoopbackHttpConnectRelay(config)
                    "http://127.0.0.1:${relay.port}"
                } else {
                    DesktopProxy.buildHelperProxyServerUrl(config)
                }
            } else {
                null
            }
        if (proxyServerUrl != null) {
            builder.command().add("--proxy-stdin")
        }
        val process = builder.redirectErrorStream(false).redirectError(ProcessBuilder.Redirect.DISCARD).start()
        try {
            if (proxyServerUrl != null) {
                process.outputStream.use { stdin ->
                    stdin.write("$proxyServerUrl\n".toByteArray(StandardCharsets.UTF_8))
                    stdin.flush()
                }
            }
            suspendCancellableCoroutine { continuation ->
                continuation.invokeOnCancellation { process.destroyForcibly() }
                try {
                    val bytes = process.inputStream.use { it.readNBytes(MAX_HELPER_OUTPUT_BYTES + 1) }
                    check(bytes.size <= MAX_HELPER_OUTPUT_BYTES) { "Login helper output exceeded the size limit" }
                    val content = if (process.waitFor() == 0) bytes.decodeToString() else ""
                    continuation.resume(content)
                } catch (error: Exception) {
                    continuation.resumeWithException(error)
                }
            }
        } finally {
            if (process.isAlive) process.destroyForcibly()
            relay?.close()
        }
    }

private const val MAX_HELPER_OUTPUT_BYTES = 1024 * 1024
