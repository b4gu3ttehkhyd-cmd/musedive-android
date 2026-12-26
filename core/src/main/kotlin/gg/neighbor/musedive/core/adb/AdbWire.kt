// Adapted from Shizuku (AdbProtocol.kt, AdbMessage.kt, AdbKey.kt),
// Copyright RikkaW and Shizuku contributors. Licensed under the Apache License, Version 2.0.
// SPDX-License-Identifier: Apache-2.0

package gg.neighbor.musedive.core.adb

import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.interfaces.RSAPublicKey
import java.util.Base64

/** ADB wire protocol constants for both classic TCP (`tcpip 5555`) and TLS (`_adb-tls-connect._tcp`). */
object AdbProtocol {
    const val A_CNXN = 0x4e584e43
    const val A_AUTH = 0x48545541
    const val A_OPEN = 0x4e45504f
    const val A_OKAY = 0x59414b4f
    const val A_CLSE = 0x45534c43
    const val A_WRTE = 0x45545257
    const val A_STLS = 0x534c5453

    const val A_VERSION = 0x01000000
    const val A_MAXDATA = 4096
    const val A_STLS_VERSION = 0x01000000

    const val ADB_AUTH_TOKEN = 1
    const val ADB_AUTH_SIGNATURE = 2
    const val ADB_AUTH_RSAPUBLICKEY = 3
}

/** One framed ADB transport packet (24-byte LE header + optional payload). */
data class AdbPacket(
    val command: Int,
    val arg0: Int,
    val arg1: Int,
    val dataLength: Int,
    val dataCrc32: Int,
    val magic: Int,
    val data: ByteArray?,
) {
    constructor(command: Int, arg0: Int, arg1: Int, text: String) : this(
        command, arg0, arg1, "$text\u0000".encodeToByteArray(),
    )

    constructor(command: Int, arg0: Int, arg1: Int, data: ByteArray? = null) : this(
        command = command,
        arg0 = arg0,
        arg1 = arg1,
        dataLength = data?.size ?: 0,
        dataCrc32 = checksum(data),
        magic = command xor -1,
        data = data,
    )

    fun validateOrThrow() {
        require(command == (magic xor -1)) { "invalid ADB packet magic" }
        require(dataLength == 0 || checksum(data) == dataCrc32) { "invalid ADB packet checksum" }
    }

    fun encode(): ByteArray {
        val buf = ByteBuffer.allocate(HEADER_LENGTH + (data?.size ?: 0)).order(ByteOrder.LITTLE_ENDIAN)
        buf.putInt(command)
        buf.putInt(arg0)
        buf.putInt(arg1)
        buf.putInt(dataLength)
        buf.putInt(dataCrc32)
        buf.putInt(magic)
        if (data != null) buf.put(data)
        return buf.array()
    }

    companion object {
        const val HEADER_LENGTH = 24

        fun checksum(data: ByteArray?): Int {
            if (data == null) return 0
            var sum = 0
            for (b in data) sum += b.toInt() and 0xFF
            return sum
        }
    }
}

/** Encodes a 2048-bit [RSAPublicKey] into Android's `libcrypto_utils` ADB public key format. */
object AdbPubKeyEncoder {
    private const val MODULUS_BYTES = 256
    private const val MODULUS_WORDS = MODULUS_BYTES / 4
    private const val STRUCT_BYTES = 524

    fun encode(publicKey: RSAPublicKey, name: String): ByteArray {
        val r32 = BigInteger.ZERO.setBit(32)
        val n0inv = publicKey.modulus.remainder(r32).modInverse(r32).negate()
        val r = BigInteger.ZERO.setBit(MODULUS_BYTES * 8)
        val rr = r.modPow(BigInteger.valueOf(2), publicKey.modulus)

        val buf = ByteBuffer.allocate(STRUCT_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        buf.putInt(MODULUS_WORDS)
        buf.putInt(n0inv.toInt())
        toLeWords(publicKey.modulus).forEach(buf::putInt)
        toLeWords(rr).forEach(buf::putInt)
        buf.putInt(publicKey.publicExponent.toInt())

        val b64 = Base64.getEncoder().encode(buf.array())
        val suffix = " $name\u0000".encodeToByteArray()
        return b64 + suffix
    }

    private fun toLeWords(value: BigInteger): IntArray {
        val words = IntArray(MODULUS_WORDS)
        val r32 = BigInteger.ZERO.setBit(32)
        var tmp = value
        for (i in 0 until MODULUS_WORDS) {
            val qr = tmp.divideAndRemainder(r32)
            tmp = qr[0]
            words[i] = qr[1].toInt()
        }
        return words
    }
}
