// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.neighbor.musedive.vdisplay

import android.content.Context
import gg.neighbor.musedive.museDive
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * High-level wireless starter for MuseDive's built-in UID 2000 server:
 * - Android 11+ Wireless Debugging (pair with 6-digit code + start with no computer).
 * - Huawei / HarmonyOS Wi-Fi ADB (`adb tcpip 5555` once on PC, unplug, then start over Wi-Fi from MuseDive).
 */
object EmbeddedAdbStarter {
    data class Outcome(val ok: Boolean, val message: String)

    @Volatile private var cachedKey: AdbKeyManager? = null

    private fun key(context: Context): AdbKeyManager =
        cachedKey ?: synchronized(this) {
            cachedKey ?: AdbKeyManager(context.applicationContext).also { cachedKey = it }
        }

    suspend fun pairWireless(context: Context, port: Int, pairingCode: String): Outcome = withContext(Dispatchers.IO) {
        val code = pairingCode.trim()
        if (port !in 1..65535) return@withContext Outcome(false, "Enter a valid pairing port (1–65535).")
        if (code.length != 6 || !code.all(Char::isDigit)) {
            return@withContext Outcome(false, "Enter the 6-digit pairing code shown in Wireless debugging.")
        }
        runCatching {
            LocalAdbClient.pair("127.0.0.1", port, code, key(context))
            Outcome(true, "Paired with Wireless debugging. Now tap Start Wirelessly.")
        }.getOrElse { err ->
            Outcome(false, "Pairing failed: ${friendlyError(err)}")
        }
    }

    suspend fun startOverWireless(context: Context, port: Int): Outcome =
        startOverAdb(context, host = "127.0.0.1", port = port, modeLabel = "Wireless debugging")

    suspend fun startOverWifiTcpip(context: Context, host: String, port: Int): Outcome =
        startOverAdb(context, host = host.trim().ifEmpty { "127.0.0.1" }, port = port, modeLabel = "Wi-Fi ADB")

    private suspend fun startOverAdb(context: Context, host: String, port: Int, modeLabel: String): Outcome =
        withContext(Dispatchers.IO) {
            if (port !in 1..65535) return@withContext Outcome(false, "Enter a valid port (1–65535).")
            val app = context.applicationContext
            // Refresh start.sh right before launching so the script is always up to date.
            EmbeddedShizukuServer.ensureStartScript(app)
            val remoteCmd = "sh /sdcard/Android/data/${app.packageName}/files/start.sh"
            runCatching {
                val output = LocalAdbClient.runShell(host, port, remoteCmd, key(app))
                // Give EmbeddedShizukuServer a moment to deliver its binder to EmbeddedServerProvider.
                repeat(12) {
                    if (EmbeddedServerProvider.isAlive()) return@repeat
                    delay(250L)
                }
                val state = app.museDive.virtualDisplay.refreshShizukuStatus()
                val connected = EmbeddedServerProvider.isAlive() || state == VirtualDisplayController.ShizukuState.READY
                if (connected) {
                    Outcome(true, "Built-in server started over $modeLabel.")
                } else {
                    val snippet = output.lines().lastOrNull { it.isNotBlank() }?.take(140)
                    Outcome(
                        false,
                        if (!snippet.isNullOrBlank()) "Command ran ($snippet), waiting for server to connect."
                        else "Command sent over $modeLabel, but the server did not connect yet. Tap Check Status Again.",
                    )
                }
            }.getOrElse { err ->
                Outcome(false, "$modeLabel start failed: ${friendlyError(err)}")
            }
        }

    private fun friendlyError(err: Throwable): String {
        val msg = err.message?.takeIf { it.isNotBlank() } ?: err.javaClass.simpleName
        return when {
            msg.contains("ECONNREFUSED", ignoreCase = true) || msg.contains("Connection refused", ignoreCase = true) ->
                "Connection refused. Make sure Wireless debugging (or adb tcpip 5555) is enabled and the port is right."
            msg.contains("timed out", ignoreCase = true) ->
                "Timed out. Check the IP/port and accept any 'Allow USB debugging?' prompt on screen."
            else -> msg
        }
    }
}
