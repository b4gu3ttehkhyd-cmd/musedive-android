// Adapted from BoringSSL (crypto/curve25519/spake25519.cc, ISC/Apache-2.0) and Shizuku
// (adb_pairing.cpp, Apache-2.0) for pure-JVM Kotlin with zero native NDK dependency.
// SPDX-License-Identifier: Apache-2.0

package gg.neighbor.musedive.core.adb

import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Pure-JVM implementation of BoringSSL's SPAKE2-Ed25519 (`SPAKE2_CTX_new` / `SPAKE2_generate_msg` /
 * `SPAKE2_process_msg`) used by Android 11+ Wireless Debugging (`adbd` pairing).
 */
class Spake2Ed25519(
    private val role: Role,
    private val myName: ByteArray,
    private val theirName: ByteArray,
    private val random: SecureRandom = SecureRandom(),
) {
    enum class Role { ALICE, BOB }

    private var privateKey: BigInteger? = null
    private var passwordScalar: BigInteger? = null
    private var passwordHash: ByteArray? = null
    private var myMsg: ByteArray? = null

    fun generateMessage(password: ByteArray): ByteArray {
        check(myMsg == null) { "generateMessage already called" }

        val randBytes = ByteArray(64).also(random::nextBytes)
        // Multiply reduced scalar by cofactor 8 (left_shift_3 in BoringSSL) to clear small-order subgroup.
        val priv = scReduce(randBytes).shiftLeft(3)
        privateKey = priv

        val pwHash = sha512(password)
        passwordHash = pwHash
        var pwScalar = scReduce(pwHash)
        // BoringSSL password_scalar_hack: add multiples of L so bottom 3 bits are 0 while congruent mod L.
        if (pwScalar.testBit(0)) pwScalar = pwScalar.add(L)
        if (pwScalar.testBit(1)) pwScalar = pwScalar.add(L.shiftLeft(1))
        if (pwScalar.testBit(2)) pwScalar = pwScalar.add(L.shiftLeft(2))
        passwordScalar = pwScalar

        val p = EdPoint.BASE.scalarMul(priv)
        val maskPoint = (if (role == Role.ALICE) POINT_M else POINT_N).scalarMul(pwScalar)
        val msg = p.add(maskPoint).encode()
        myMsg = msg
        return msg.copyOf()
    }

    fun processPeerMessage(theirMsg: ByteArray): ByteArray {
        val priv = requireNotNull(privateKey) { "call generateMessage first" }
        val pwScalar = requireNotNull(passwordScalar)
        val pwHash = requireNotNull(passwordHash)
        val ourMsg = requireNotNull(myMsg)
        require(theirMsg.size == 32) { "peer SPAKE2 message must be 32 bytes" }

        val qStar = EdPoint.decode(theirMsg) ?: throw IllegalArgumentException("peer SPAKE2 point not on Ed25519")
        val peerMask = (if (role == Role.ALICE) POINT_N else POINT_M).scalarMul(pwScalar)
        val q = qStar.sub(peerMask)
        val dhShared = q.scalarMul(priv).encode()

        val md = MessageDigest.getInstance("SHA-512")
        fun updateLenPrefixed(bytes: ByteArray) {
            val lenBuf = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(bytes.size.toLong()).array()
            md.update(lenBuf)
            md.update(bytes)
        }
        if (role == Role.ALICE) {
            updateLenPrefixed(myName)
            updateLenPrefixed(theirName)
            updateLenPrefixed(ourMsg)
            updateLenPrefixed(theirMsg)
        } else {
            updateLenPrefixed(theirName)
            updateLenPrefixed(myName)
            updateLenPrefixed(theirMsg)
            updateLenPrefixed(ourMsg)
        }
        updateLenPrefixed(dhShared)
        updateLenPrefixed(pwHash)
        return md.digest()
    }

    /** Twisted Edwards curve point on Ed25519: -x^2 + y^2 = 1 + d*x^2*y^2 (mod p). */
    internal data class EdPoint(val x: BigInteger, val y: BigInteger) {
        fun isOnCurve(): Boolean {
            val x2 = x.multiply(x).mod(P)
            val y2 = y.multiply(y).mod(P)
            val lhs = y2.subtract(x2).mod(P)
            val rhs = BigInteger.ONE.add(D.multiply(x2).mod(P).multiply(y2)).mod(P)
            return lhs == rhs
        }

        fun negate(): EdPoint = EdPoint(if (x == BigInteger.ZERO) BigInteger.ZERO else P.subtract(x), y)

        fun add(other: EdPoint): EdPoint {
            val x1x2 = x.multiply(other.x).mod(P)
            val y1y2 = y.multiply(other.y).mod(P)
            val x1y2 = x.multiply(other.y).mod(P)
            val y1x2 = y.multiply(other.x).mod(P)
            val dx1x2y1y2 = D.multiply(x1x2).mod(P).multiply(y1y2).mod(P)
            val nx = x1y2.add(y1x2).mod(P)
            val dx = BigInteger.ONE.add(dx1x2y1y2).mod(P)
            val ny = y1y2.add(x1x2).mod(P)
            val dy = BigInteger.ONE.subtract(dx1x2y1y2).mod(P)
            return EdPoint(nx.multiply(inv(dx)).mod(P), ny.multiply(inv(dy)).mod(P))
        }

        fun sub(other: EdPoint): EdPoint = add(other.negate())

        fun scalarMul(k: BigInteger): EdPoint {
            var res = IDENTITY
            var addend = this
            var n = k
            while (n.signum() > 0) {
                if (n.testBit(0)) res = res.add(addend)
                addend = addend.add(addend)
                n = n.shiftRight(1)
            }
            return res
        }

        fun encode(): ByteArray {
            val out = toLittleEndian32(y)
            if (x.testBit(0)) out[31] = (out[31].toInt() or 0x80).toByte()
            return out
        }

        companion object {
            val IDENTITY = EdPoint(BigInteger.ZERO, BigInteger.ONE)

            val BASE: EdPoint = run {
                val y = BigInteger.valueOf(4).multiply(inv(BigInteger.valueOf(5))).mod(P)
                val x = recoverX(y, signBit = 0)!!
                EdPoint(x, y)
            }

            fun decode(bytes: ByteArray): EdPoint? {
                if (bytes.size != 32) return null
                val sign = (bytes[31].toInt() ushr 7) and 1
                val yBytes = bytes.copyOf()
                yBytes[31] = (yBytes[31].toInt() and 0x7F).toByte()
                val y = fromLittleEndian(yBytes)
                if (y >= P) return null
                val x = recoverX(y, sign) ?: return null
                val pt = EdPoint(x, y)
                return if (pt.isOnCurve()) pt else null
            }

            private fun recoverX(y: BigInteger, signBit: Int): BigInteger? {
                val y2 = y.multiply(y).mod(P)
                val u = y2.subtract(BigInteger.ONE).mod(P)
                val v = D.multiply(y2).add(BigInteger.ONE).mod(P)
                val x2 = u.multiply(inv(v)).mod(P)
                if (x2 == BigInteger.ZERO) return if (signBit == 0) BigInteger.ZERO else null
                var x = x2.modPow(P_PLUS_3_DIV_8, P)
                if (x.multiply(x).mod(P) != x2) {
                    x = x.multiply(SQRT_M1).mod(P)
                }
                if (x.multiply(x).mod(P) != x2) return null
                if ((if (x.testBit(0)) 1 else 0) != signBit) {
                    x = P.subtract(x)
                }
                return x
            }
        }
    }

    companion object {
        // Note: BoringSSL/adbd uses sizeof("adb pair client") = 16 including trailing NUL byte.
        val ADB_CLIENT_NAME: ByteArray = "adb pair client\u0000".encodeToByteArray()
        val ADB_SERVER_NAME: ByteArray = "adb pair server\u0000".encodeToByteArray()

        internal val P: BigInteger = BigInteger.ONE.shiftLeft(255).subtract(BigInteger.valueOf(19))
        internal val L: BigInteger = BigInteger.ONE.shiftLeft(252)
            .add(BigInteger("27742317777372353535851937790883648493"))
        private val D: BigInteger = BigInteger.valueOf(-121665).multiply(inv(BigInteger.valueOf(121666))).mod(P)
        private val P_PLUS_3_DIV_8: BigInteger = P.add(BigInteger.valueOf(3)).shiftRight(3)
        private val SQRT_M1: BigInteger = BigInteger.valueOf(2).modPow(P.subtract(BigInteger.ONE).shiftRight(2), P)

        // BoringSSL kSpakeMSmallPrecomp[0] (i=1 -> 1*M): (x LE 32B, y LE 32B).
        internal val POINT_M = EdPoint(
            x = fromLittleEndian(hex("c8a663c597f1ee40ab6242ee256f326c752ca7d3bd323b1e119cbd04a9786f45")),
            y = fromLittleEndian(hex("5ada7e4bf6ddd9adb6626d32131c6b5c51a1e347a3478f53cfcf441b88eed12e")),
        )

        // BoringSSL kSpakeNSmallPrecomp[0] (i=1 -> 1*N): (x LE 32B, y LE 32B).
        internal val POINT_N = EdPoint(
            x = fromLittleEndian(hex("201bc5b343177110441e73b3ae3fbf9ff544c8138fd101c28a1a6dea4d005d6e")),
            y = fromLittleEndian(hex("10e3df0ae37d8e7a99b5fe74b44672103dbddcbd06af680d71329a11693bc778")),
        )

        private fun inv(a: BigInteger): BigInteger = a.mod(P).modInverse(P)

        private fun scReduce(bytesLe: ByteArray): BigInteger = fromLittleEndian(bytesLe).mod(L)

        private fun sha512(data: ByteArray): ByteArray = MessageDigest.getInstance("SHA-512").digest(data)

        private fun fromLittleEndian(le: ByteArray): BigInteger {
            val be = ByteArray(le.size + 1)
            for (i in le.indices) be[le.size - i] = le[i]
            return BigInteger(be)
        }

        private fun toLittleEndian32(v: BigInteger): ByteArray {
            val be = v.toByteArray()
            val out = ByteArray(32)
            for (i in be.indices) {
                val target = be.size - 1 - i
                if (target in 0..31) out[target] = be[i]
            }
            return out
        }

        private fun hex(s: String): ByteArray = ByteArray(s.length / 2) { i ->
            s.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
    }
}

/**
 * HKDF-SHA256 + AES-128-GCM peer-info cipher matching BoringSSL `adb_pairing.cpp`:
 * info = `"adb pairing_auth aes-128-gcm key"`, 16-byte key, 12-byte LE counter nonce.
 */
class AdbPairingCipher(keyMaterial: ByteArray) {
    private val aesKey = SecretKeySpec(hkdfSha256(keyMaterial, INFO, 16), "AES")
    private var encSeq: Long = 0L
    private var decSeq: Long = 0L

    fun encrypt(plaintext: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, aesKey, GCMParameterSpec(128, nonce(encSeq++)))
        return cipher.doFinal(plaintext)
    }

    fun decrypt(ciphertext: ByteArray): ByteArray? = runCatching {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, aesKey, GCMParameterSpec(128, nonce(decSeq++)))
        cipher.doFinal(ciphertext)
    }.getOrNull()

    private fun nonce(seq: Long): ByteArray =
        ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN).putLong(seq).array()

    companion object {
        private val INFO = "adb pairing_auth aes-128-gcm key".encodeToByteArray()

        internal fun hkdfSha256(ikm: ByteArray, info: ByteArray, length: Int): ByteArray {
            val prk = hmacSha256(ByteArray(32), ikm)
            val okm = ByteArray(length)
            var prev = ByteArray(0)
            var offset = 0
            var counter = 1
            while (offset < length) {
                val input = ByteArray(prev.size + info.size + 1)
                prev.copyInto(input, 0)
                info.copyInto(input, prev.size)
                input[input.lastIndex] = counter.toByte()
                prev = hmacSha256(prk, input)
                val copy = minOf(prev.size, length - offset)
                prev.copyInto(okm, offset, 0, copy)
                offset += copy
                counter++
            }
            return okm
        }

        private fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(key, "HmacSHA256"))
            return mac.doFinal(data)
        }
    }
}
