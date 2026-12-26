// Adapted from Shizuku (AdbMdns.kt), Copyright RikkaW and Shizuku contributors.
// Licensed under the Apache License, Version 2.0. See NOTICE and THIRD_PARTY_NOTICES.md.
// SPDX-License-Identifier: Apache-2.0

package gg.neighbor.musedive.vdisplay

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import java.io.IOException
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Discovers local Android 11+ Wireless Debugging ports over mDNS (`_adb-tls-pairing._tcp` and `_adb-tls-connect._tcp`)
 * so the user doesn't have to type the port manually.
 */
class AdbMdnsDiscovery(context: Context) {
    private val nsd = context.applicationContext.getSystemService(NsdManager::class.java)

    private val _pairingPort = MutableStateFlow<Int?>(null)
    val pairingPort: StateFlow<Int?> = _pairingPort.asStateFlow()

    private val _connectPort = MutableStateFlow<Int?>(null)
    val connectPort: StateFlow<Int?> = _connectPort.asStateFlow()

    private var pairingWatcher: ServiceWatcher? = null
    private var connectWatcher: ServiceWatcher? = null

    fun start() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R || nsd == null) return
        if (pairingWatcher == null) {
            pairingWatcher = ServiceWatcher(nsd, TLS_PAIRING) { _pairingPort.value = it }.also { it.start() }
        }
        if (connectWatcher == null) {
            connectWatcher = ServiceWatcher(nsd, TLS_CONNECT) { _connectPort.value = it }.also { it.start() }
        }
    }

    fun stop() {
        pairingWatcher?.stop()
        pairingWatcher = null
        connectWatcher?.stop()
        connectWatcher = null
    }

    private class ServiceWatcher(
        private val nsd: NsdManager,
        private val serviceType: String,
        private val onPort: (Int?) -> Unit,
    ) {
        @Volatile private var running = false
        @Volatile private var registered = false
        @Volatile private var activeName: String? = null

        private val discoveryListener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(type: String) {
                registered = true
            }

            override fun onDiscoveryStopped(type: String) {
                registered = false
            }

            override fun onStartDiscoveryFailed(type: String, errorCode: Int) {
                registered = false
            }

            override fun onStopDiscoveryFailed(type: String, errorCode: Int) {
                registered = false
            }

            override fun onServiceFound(info: NsdServiceInfo) {
                if (!running) return
                @Suppress("DEPRECATION")
                runCatching {
                    nsd.resolveService(info, object : NsdManager.ResolveListener {
                        override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) = Unit
                        override fun onServiceResolved(resolved: NsdServiceInfo) {
                            if (!running) return
                            @Suppress("DEPRECATION")
                            val hostAddr = resolved.host?.hostAddress ?: return
                            val port = resolved.port
                            if (port > 0 && isLocalAddress(hostAddr) && isPortBoundLocally(port)) {
                                activeName = resolved.serviceName
                                onPort(port)
                            }
                        }
                    })
                }
            }

            override fun onServiceLost(info: NsdServiceInfo) {
                if (info.serviceName == activeName) {
                    activeName = null
                    onPort(null)
                }
            }
        }

        fun start() {
            if (running) return
            running = true
            runCatching { nsd.discoverServices(serviceType, NsdManager.PROTOCOL_DNS_SD, discoveryListener) }
        }

        fun stop() {
            if (!running) return
            running = false
            if (registered) {
                runCatching { nsd.stopServiceDiscovery(discoveryListener) }
            }
        }

        private fun isLocalAddress(hostAddr: String): Boolean = runCatching {
            NetworkInterface.getNetworkInterfaces().asSequence().any { ni ->
                ni.inetAddresses.asSequence().any { it.hostAddress == hostAddr }
            }
        }.getOrDefault(false)

        private fun isPortBoundLocally(port: Int): Boolean = try {
            ServerSocket().use {
                it.bind(InetSocketAddress("127.0.0.1", port), 1)
                false
            }
        } catch (_: IOException) {
            true
        }
    }

    companion object {
        const val TLS_PAIRING = "_adb-tls-pairing._tcp"
        const val TLS_CONNECT = "_adb-tls-connect._tcp"
    }
}
