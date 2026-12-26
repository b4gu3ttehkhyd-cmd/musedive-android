// Adapted from Shizuku (AdbKey.kt), Copyright RikkaW and Shizuku contributors.
// Licensed under the Apache License, Version 2.0. See NOTICE and THIRD_PARTY_NOTICES.md.
// SPDX-License-Identifier: Apache-2.0

package gg.neighbor.musedive.vdisplay

import android.annotation.SuppressLint
import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import gg.neighbor.musedive.core.adb.AdbPubKeyEncoder
import java.io.ByteArrayInputStream
import java.math.BigInteger
import java.net.Socket
import java.security.Key
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.Principal
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.interfaces.RSAPrivateKey
import java.security.interfaces.RSAPublicKey
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.RSAKeyGenParameterSpec
import java.security.spec.RSAPublicKeySpec
import java.util.Date
import java.util.Locale
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.spec.GCMParameterSpec
import javax.net.ssl.SSLContext
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509TrustManager
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x509.SubjectPublicKeyInfo
import org.bouncycastle.cert.X509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import org.conscrypt.Conscrypt

/**
 * Manages MuseDive's persistent 2048-bit RSA ADB keypair and self-signed X.509 certificate for both
 * Android 11+ Wireless Debugging (TLSv1.3) and Huawei/HarmonyOS Wi-Fi ADB (`adb tcpip 5555` AUTH).
 */
class AdbKeyManager(context: Context, name: String = "MuseDive") {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val privateKey: RSAPrivateKey
    private val publicKey: RSAPublicKey
    private val certificate: X509Certificate

    val adbPublicKey: ByteArray by lazy { AdbPubKeyEncoder.encode(publicKey, name) }

    init {
        privateKey = loadOrCreatePrivateKey()
        publicKey = KeyFactory.getInstance("RSA")
            .generatePublic(RSAPublicKeySpec(privateKey.modulus, RSAKeyGenParameterSpec.F4)) as RSAPublicKey

        val signer = JcaContentSignerBuilder("SHA256withRSA").build(privateKey)
        val holder = X509v3CertificateBuilder(
            X500Name("CN=00"),
            BigInteger.ONE,
            Date(0),
            Date(2461449600_000L),
            Locale.ROOT,
            X500Name("CN=00"),
            SubjectPublicKeyInfo.getInstance(publicKey.encoded),
        ).build(signer)
        certificate = CertificateFactory.getInstance("X.509")
            .generateCertificate(ByteArrayInputStream(holder.encoded)) as X509Certificate
    }

    /** Signs a 20-byte ADB `ADB_AUTH_TOKEN` using raw RSA PKCS#1 v1.5 SHA-1 padding. */
    fun sign(token: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("RSA/ECB/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, privateKey)
        cipher.update(SHA1_PKCS1_PADDING)
        return cipher.doFinal(token)
    }

    /** Conscrypt-backed TLSv1.3 SSLContext so `Conscrypt.exportKeyingMaterial` works without hidden APIs. */
    val tlsContext: SSLContext by lazy {
        val ctx = SSLContext.getInstance("TLSv1.3", Conscrypt.newProvider())
        ctx.init(arrayOf(keyManager), arrayOf(trustAllManager), SecureRandom())
        ctx
    }

    private fun loadOrCreatePrivateKey(): RSAPrivateKey {
        val encKey = runCatching { getOrCreateAesKey() }.getOrNull()
        val stored = prefs.getString(KEY_PRIVATE, null)
        if (!stored.isNullOrBlank()) {
            runCatching {
                val raw = Base64.decode(stored, Base64.NO_WRAP)
                val pkcs8 = if (encKey != null && prefs.getBoolean(KEY_ENCRYPTED, true)) {
                    decrypt(encKey, raw)
                } else {
                    raw
                }
                if (pkcs8 != null) {
                    return KeyFactory.getInstance("RSA")
                        .generatePrivate(PKCS8EncodedKeySpec(pkcs8)) as RSAPrivateKey
                }
            }
        }

        val gen = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_RSA)
        gen.initialize(RSAKeyGenParameterSpec(2048, RSAKeyGenParameterSpec.F4))
        val priv = gen.generateKeyPair().private as RSAPrivateKey

        val encrypted = if (encKey != null) runCatching { encrypt(encKey, priv.encoded) }.getOrNull() else null
        if (encrypted != null) {
            prefs.edit()
                .putString(KEY_PRIVATE, Base64.encodeToString(encrypted, Base64.NO_WRAP))
                .putBoolean(KEY_ENCRYPTED, true)
                .apply()
        } else {
            prefs.edit()
                .putString(KEY_PRIVATE, Base64.encodeToString(priv.encoded, Base64.NO_WRAP))
                .putBoolean(KEY_ENCRYPTED, false)
                .apply()
        }
        return priv
    }

    private fun getOrCreateAesKey(): Key {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        ks.getKey(KEYSTORE_ALIAS, null)?.let { return it }
        val spec = KeyGenParameterSpec.Builder(
            KEYSTORE_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE).run {
            init(spec)
            generateKey()
        }
    }

    private fun encrypt(key: Key, plaintext: ByteArray): ByteArray {
        val cipher = Cipher.getInstance(AES_GCM)
        cipher.init(Cipher.ENCRYPT_MODE, key)
        cipher.updateAAD(AAD)
        val out = ByteArray(IV_BYTES + plaintext.size + TAG_BYTES)
        cipher.doFinal(plaintext, 0, plaintext.size, out, IV_BYTES)
        System.arraycopy(cipher.iv, 0, out, 0, IV_BYTES)
        return out
    }

    private fun decrypt(key: Key, ciphertext: ByteArray): ByteArray? {
        if (ciphertext.size < IV_BYTES + TAG_BYTES) return null
        val cipher = Cipher.getInstance(AES_GCM)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BYTES * 8, ciphertext, 0, IV_BYTES))
        cipher.updateAAD(AAD)
        return cipher.doFinal(ciphertext, IV_BYTES, ciphertext.size - IV_BYTES)
    }

    private val keyManager = object : X509ExtendedKeyManager() {
        private val alias = "musedive_adb"
        override fun chooseClientAlias(keyTypes: Array<out String>, issuers: Array<out Principal>?, socket: Socket?): String? =
            if (keyTypes.any { it == "RSA" }) alias else null
        override fun getCertificateChain(alias: String?): Array<X509Certificate>? =
            if (alias == this.alias) arrayOf(certificate) else null
        override fun getPrivateKey(alias: String?): PrivateKey? =
            if (alias == this.alias) privateKey else null
        override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? = null
        override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? = null
        override fun chooseServerAlias(keyType: String?, issuers: Array<out Principal>?, socket: Socket?): String? = null
    }

    @SuppressLint("CustomX509TrustManager", "TrustAllX509TrustManager")
    private val trustAllManager = object : X509TrustManager {
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }

    private companion object {
        const val PREFS_NAME = "musedive_adb_key"
        const val KEY_PRIVATE = "adb_priv"
        const val KEY_ENCRYPTED = "adb_priv_enc"
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val KEYSTORE_ALIAS = "musedive_adb_key_aes"
        const val AES_GCM = "AES/GCM/NoPadding"
        const val IV_BYTES = 12
        const val TAG_BYTES = 16
        val AAD = ByteArray(16).also { "adbkey".toByteArray().copyInto(it) }

        val SHA1_PKCS1_PADDING = byteArrayOf(
            0x00, 0x01, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1,
            -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1,
            -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1,
            -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1,
            -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1,
            -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1,
            -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1,
            -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1,
            -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1,
            -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1,
            -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1,
            -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1,
            -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1,
            -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1,
            -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1,
            -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1,
            -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, 0x00,
            0x30, 0x21, 0x30, 0x09, 0x06, 0x05, 0x2b, 0x0e, 0x03, 0x02, 0x1a, 0x05, 0x00,
            0x04, 0x14,
        )
    }
}
