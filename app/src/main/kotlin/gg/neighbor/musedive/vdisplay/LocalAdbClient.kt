// Adapted from Shizuku (AdbClient.kt, AdbPairingClient.kt),
// Copyright RikkaW and Shizuku contributors. Licensed under the Apache License, Version 2.0.
// SPDX-License-Identifier: Apache-2.0

package gg.neighbor.musedive.vdisplay

import gg.neighbor.musedive.core.adb.AdbPacket
import gg.neighbor.musedive.core.adb.AdbPairingCipher
import gg.neighbor.musedive.core.adb.AdbProtocol.ADB_AUTH_RSAPUBLICKEY
import gg.neighbor.musedive.core.adb.AdbProtocol.ADB_AUTH_SIGNATURE
import gg.neighbor.musedive.core.adb.AdbProtocol.ADB_AUTH_TOKEN
import gg.neighbor.musedive.core.adb.AdbProtocol.A_AUTH
import gg.neighbor.musedive.core.adb.AdbProtocol.A_CLSE
import gg.neighbor.musedive.core.adb.AdbProtocol.A_CNXN
import gg.neighbor.musedive.core.adb.AdbProtocol.A_MAXDATA
import gg.neighbor.musedive.core.adb.AdbProtocol.A_OKAY
import gg.neighbor.musedive.core.adb.AdbProtocol.A_OPEN
import gg.neighbor.musedive.core.adb.AdbProtocol.A_STLS
import gg.neighbor.musedive.core.adb.AdbProtocol.A_STLS_VERSION
import gg.neighbor.musedive.core.adb.AdbProtocol.A_VERSION
import gg.neighbor.musedive.core.adb.AdbProtocol.A_WRTE
import gg.neighbor.musedive.core.adb.Spake2Ed25519
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.net.ssl.SSLSocket
import org.conscrypt.Conscrypt

/**
 * Pure-Kotlin ADB client supporting:
 * 1. Android 11+ Wireless Debugging pairing (`_adb-tls-pairing._tcp`: TLSv1.3 + Conscrypt EKM + SPAKE2-Ed25519).
 * 2. Android 11+ Wireless Debugging shell (`_adb-tls-connect._tcp`: `A_STLS` TLSv1.3).
 * 3. Classic TCP/IP ADB shell (`adb tcpip 5555` on Huawei/HarmonyOS: `A_AUTH` RSA signature / pubkey).
 */
object LocalAdbClient {
    private const val CONNECT_TIMEOUT_MS = 10_000
    private const val READ_TIMEOUT_MS = 35_000

    private const val PAIR_HEADER_VERSION: Byte = 1
    private const val PAIR_TYPE_SPAKE2_MSG: Byte = 0
    private const val PAIR_TYPE_PEER_INFO: Byte = 1
    private const val PAIR_HEADER_SIZE = 6
    private const val MAX_PEER_INFO_SIZE = 8192
    private const val MAX_PAIR_PAYLOAD = MAX_PEER_INFO_SIZE * 2
    private const val EXPORTED_KEY_LABEL = "adb-label\u0000"
    private const val EXPORTED_KEY_SIZE = 64

    /** Pairs MuseDive's RSA key with Android 11+ Wireless Debugging using the 6-digit pairing code. */
    fun pair(host: String, port: Int, pairingCode: String, key: AdbKeyManager) {
        val socket = Socket()
        socket.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
        socket.tcpNoDelay = true
        socket.soTimeout = READ_TIMEOUT_MS
        val sslSocket = key.tlsContext.socketFactory.createSocket(socket, host, port, true) as SSLSocket
        sslSocket.use { tls ->
            tls.startHandshake()
            val input = DataInputStream(tls.inputStream)
            val output = DataOutputStream(tls.outputStream)

            val ekm = Conscrypt.exportKeyingMaterial(tls, EXPORTED_KEY_LABEL, null, EXPORTED_KEY_SIZE)
                ?: error("TLS keying material export unavailable")
            val codeBytes = pairingCode.trim().encodeToByteArray()
            val password = ByteArray(codeBytes.size + ekm.size).apply {
                codeBytes.copyInto(this, 0)
                ekm.copyInto(this, codeBytes.size)
            }

            val spake = Spake2Ed25519(
                Spake2Ed25519.Role.ALICE,
                Spake2Ed25519.ADB_CLIENT_NAME,
                Spake2Ed25519.ADB_SERVER_NAME,
            )
            val ourMsg = spake.generateMessage(password)
            writePairPacket(output, PAIR_TYPE_SPAKE2_MSG, ourMsg)

            val (peerType, peerSpakeMsg) = readPairPacket(input)
            check(peerType == PAIR_TYPE_SPAKE2_MSG) { "Unexpected pairing packet type $peerType" }

            val keyMaterial = spake.processPeerMessage(peerSpakeMsg)
            val cipher = AdbPairingCipher(keyMaterial)

            // PeerInfo: 1 byte type (0 = ADB_RSA_PUB_KEY) + 8191 bytes zero-padded ADB pubkey.
            val peerInfoBuf = ByteArray(MAX_PEER_INFO_SIZE)
            peerInfoBuf[0] = 0
            val pub = key.adbPublicKey
            pub.copyInto(peerInfoBuf, 1, 0, pub.size.coerceAtMost(MAX_PEER_INFO_SIZE - 1))

            val encrypted = cipher.encrypt(peerInfoBuf)
            writePairPacket(output, PAIR_TYPE_PEER_INFO, encrypted)

            val (replyType, peerEncrypted) = readPairPacket(input)
            check(replyType == PAIR_TYPE_PEER_INFO) { "Unexpected peer-info packet type $replyType" }

            val decrypted = cipher.decrypt(peerEncrypted)
                ?: throw IllegalArgumentException("Incorrect pairing code — check the 6-digit code and port.")
            check(decrypted.size == MAX_PEER_INFO_SIZE) { "Invalid peer info length ${decrypted.size}" }
        }
    }

    /** Connects over TLS ADB (Wireless Debugging) or classic TCP/IP ADB (`tcpip 5555`) and runs [command]. */
    fun runShell(host: String, port: Int, command: String, key: AdbKeyManager): String {
        val plainSocket = Socket()
        plainSocket.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
        plainSocket.tcpNoDelay = true
        plainSocket.soTimeout = READ_TIMEOUT_MS

        var tlsSocket: SSLSocket? = null
        try {
            var input = DataInputStream(plainSocket.getInputStream())
            var output = DataOutputStream(plainSocket.getOutputStream())

            writeAdb(output, AdbPacket(A_CNXN, A_VERSION, A_MAXDATA, "host::"))
            var msg = readAdb(input)

            when (msg.command) {
                A_STLS -> {
                    writeAdb(output, AdbPacket(A_STLS, A_STLS_VERSION, 0))
                    val tls = key.tlsContext.socketFactory.createSocket(plainSocket, host, port, true) as SSLSocket
                    tlsSocket = tls
                    tls.soTimeout = READ_TIMEOUT_MS
                    tls.startHandshake()
                    input = DataInputStream(tls.inputStream)
                    output = DataOutputStream(tls.outputStream)
                    msg = readAdb(input)
                }
                A_AUTH -> {
                    val token = msg.data
                    check(msg.arg0 == ADB_AUTH_TOKEN && token != null) { "Unexpected ADB auth challenge" }
                    writeAdb(output, AdbPacket(A_AUTH, ADB_AUTH_SIGNATURE, 0, key.sign(token)))
                    msg = readAdb(input)
                    if (msg.command != A_CNXN) {
                        // First time on this phone: sends RSA pubkey and waits for user to tap Allow.
                        writeAdb(output, AdbPacket(A_AUTH, ADB_AUTH_RSAPUBLICKEY, 0, key.adbPublicKey))
                        msg = readAdb(input)
                    }
                }
            }
            check(msg.command == A_CNXN) {
                "ADB rejected connection (not paired or debugging permission denied)"
            }

            val localId = 1
            writeAdb(output, AdbPacket(A_OPEN, localId, 0, "shell:$command"))
            val openReply = readAdb(input)
            val collected = ByteArrayOutputStream()
            when (openReply.command) {
                A_OKAY -> {
                    while (true) {
                        val next = readAdb(input)
                        val remoteId = next.arg0
                        when (next.command) {
                            A_WRTE -> {
                                val chunk = next.data
                                if (chunk != null && next.dataLength > 0) collected.write(chunk, 0, next.dataLength)
                                writeAdb(output, AdbPacket(A_OKAY, localId, remoteId))
                            }
                            A_CLSE -> {
                                writeAdb(output, AdbPacket(A_CLSE, localId, remoteId))
                                break
                            }
                            else -> error("Unexpected ADB stream packet ${next.command}")
                        }
                    }
                }
                A_CLSE -> writeAdb(output, AdbPacket(A_CLSE, localId, openReply.arg0))
                else -> error("ADB shell open refused (${openReply.command})")
            }
            return collected.toByteArray().decodeToString().trim()
        } finally {
            runCatching { tlsSocket?.close() }
            runCatching { plainSocket.close() }
        }
    }

    /** Returns this device's current IPv4 Wi-Fi address (or 127.0.0.1 if unavailable). */
    fun detectLocalWifiIp(): String {
        val all = runCatching { NetworkInterface.getNetworkInterfaces()?.toList().orEmpty() }.getOrDefault(emptyList())
        var fallback: String? = null
        for (ni in all) {
            if (!ni.isUp || ni.isLoopback) continue
            for (addr in ni.inetAddresses.toList()) {
                if (addr is Inet4Address && !addr.isLoopbackAddress) {
                    val ip = addr.hostAddress ?: continue
                    if (ni.name.startsWith("wlan", ignoreCase = true)) return ip
                    if (fallback == null) fallback = ip
                }
            }
        }
        return fallback ?: "127.0.0.1"
    }

    private fun writePairPacket(out: DataOutputStream, type: Byte, payload: ByteArray) {
        val header = ByteBuffer.allocate(PAIR_HEADER_SIZE).order(ByteOrder.BIG_ENDIAN)
            .put(PAIR_HEADER_VERSION)
            .put(type)
            .putInt(payload.size)
            .array()
        out.write(header)
        out.write(payload)
        out.flush()
    }

    private fun readPairPacket(input: DataInputStream): Pair<Byte, ByteArray> {
        val headerBytes = ByteArray(PAIR_HEADER_SIZE)
        input.readFully(headerBytes)
        val buf = ByteBuffer.wrap(headerBytes).order(ByteOrder.BIG_ENDIAN)
        val version = buf.get()
        val type = buf.get()
        val size = buf.int
        check(version == PAIR_HEADER_VERSION) { "Unsupported pairing version $version" }
        check(size in 1..MAX_PAIR_PAYLOAD) { "Invalid pairing payload size $size" }
        val payload = ByteArray(size)
        input.readFully(payload)
        return type to payload
    }

    private fun writeAdb(out: DataOutputStream, pkt: AdbPacket) {
        out.write(pkt.encode())
        out.flush()
    }

    private fun readAdb(input: DataInputStream): AdbPacket {
        val hdr = ByteArray(AdbPacket.HEADER_LENGTH)
        input.readFully(hdr)
        val buf = ByteBuffer.wrap(hdr).order(ByteOrder.LITTLE_ENDIAN)
        val cmd = buf.int
        val arg0 = buf.int
        val arg1 = buf.int
        val len = buf.int
        val crc = buf.int
        val magic = buf.int
        val data = if (len > 0) ByteArray(len).also { input.readFully(it) } else null
        return AdbPacket(cmd, arg0, arg1, len, crc, magic, data).also { it.validateOrThrow() }
    }
}
