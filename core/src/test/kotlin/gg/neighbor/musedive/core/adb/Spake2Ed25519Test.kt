// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.neighbor.musedive.core.adb

import java.security.KeyPairGenerator
import java.security.interfaces.RSAPublicKey
import java.security.spec.RSAKeyGenParameterSpec
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class Spake2Ed25519Test {
    @Test
    fun baseAndBoringSslPointsLieOnEd25519() {
        assertTrue(Spake2Ed25519.EdPoint.BASE.isOnCurve(), "BASE on Ed25519")
        assertTrue(Spake2Ed25519.POINT_M.isOnCurve(), "M on Ed25519")
        assertTrue(Spake2Ed25519.POINT_N.isOnCurve(), "N on Ed25519")
        assertEquals(Spake2Ed25519.POINT_M, Spake2Ed25519.EdPoint.decode(Spake2Ed25519.POINT_M.encode()))
        assertEquals(Spake2Ed25519.POINT_N, Spake2Ed25519.EdPoint.decode(Spake2Ed25519.POINT_N.encode()))
    }

    @Test
    fun aliceAndBobDeriveIdenticalSessionKeyAndExchangePeerInfo() {
        val password = "123456-exported-tls-keying-material".encodeToByteArray()
        val alice = Spake2Ed25519(Spake2Ed25519.Role.ALICE, Spake2Ed25519.ADB_CLIENT_NAME, Spake2Ed25519.ADB_SERVER_NAME)
        val bob = Spake2Ed25519(Spake2Ed25519.Role.BOB, Spake2Ed25519.ADB_SERVER_NAME, Spake2Ed25519.ADB_CLIENT_NAME)

        val aliceMsg = alice.generateMessage(password)
        val bobMsg = bob.generateMessage(password)
        assertEquals(32, aliceMsg.size)
        assertEquals(32, bobMsg.size)

        val aliceKey = alice.processPeerMessage(bobMsg)
        val bobKey = bob.processPeerMessage(aliceMsg)
        assertEquals(64, aliceKey.size)
        assertContentEquals(aliceKey, bobKey)

        val aliceCipher = AdbPairingCipher(aliceKey)
        val bobCipher = AdbPairingCipher(bobKey)
        val payload = "MuseDive-ADB-PeerInfo".encodeToByteArray()
        val sealed = aliceCipher.encrypt(payload)
        val opened = bobCipher.decrypt(sealed)
        assertNotNull(opened)
        assertContentEquals(payload, opened)
    }

    @Test
    fun wrongPairingCodeFailsDecryption() {
        val alice = Spake2Ed25519(Spake2Ed25519.Role.ALICE, Spake2Ed25519.ADB_CLIENT_NAME, Spake2Ed25519.ADB_SERVER_NAME)
        val bob = Spake2Ed25519(Spake2Ed25519.Role.BOB, Spake2Ed25519.ADB_SERVER_NAME, Spake2Ed25519.ADB_CLIENT_NAME)

        val aliceMsg = alice.generateMessage("111111".encodeToByteArray())
        val bobMsg = bob.generateMessage("999999".encodeToByteArray())

        val aliceCipher = AdbPairingCipher(alice.processPeerMessage(bobMsg))
        val bobCipher = AdbPairingCipher(bob.processPeerMessage(aliceMsg))
        val sealed = aliceCipher.encrypt("secret".encodeToByteArray())
        assertNull(bobCipher.decrypt(sealed))
    }

    @Test
    fun adbPacketAndPubKeyEncoderWork() {
        val pkt = AdbPacket(AdbProtocol.A_CNXN, AdbProtocol.A_VERSION, AdbProtocol.A_MAXDATA, "host::")
        pkt.validateOrThrow()
        assertEquals(AdbPacket.HEADER_LENGTH + 7, pkt.encode().size)

        val gen = KeyPairGenerator.getInstance("RSA")
        gen.initialize(RSAKeyGenParameterSpec(2048, RSAKeyGenParameterSpec.F4))
        val pub = gen.generateKeyPair().public as RSAPublicKey
        val encoded = AdbPubKeyEncoder.encode(pub, "MuseDive")
        assertTrue(encoded.decodeToString().endsWith(" MuseDive\u0000"))
    }
}
