package com.shilapi.xcertplay.airplay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue

/** Test-only generated controller keys; performs the actual PairVerify exchange without secret fixtures. */
internal object AirPlaySessionTestPairing {
    fun request(session: AirPlaySession, method: String, path: String, body: ByteArray = ByteArray(0)): RtspMessage.Response =
        AirPlaySession::class.java.getDeclaredMethod("handle", RtspMessage.Request::class.java)
            .apply { isAccessible = true }
            .invoke(session, RtspMessage.Request(method, path, "RTSP/1.0", emptyMap(), body)) as RtspMessage.Response

    fun verify(session: AirPlaySession, pairings: PairingStore, saved: Boolean = true): Boolean {
        val controller = AirPlayCrypto.ed25519Generate()
        val controllerId = "generated-test-controller".toByteArray(Charsets.UTF_8)
        if (saved) pairings.save(controllerId.toString(Charsets.UTF_8), controller.publicKey)
        val ephemeral = AirPlayCrypto.x25519Generate()
        val m1 = Tlv8Codec.encode(listOf(Tlv8Item(6, byteArrayOf(1)), Tlv8Item(3, ephemeral.publicKey)))
        val m2 = Tlv8Codec.decode(request(session, "POST", "/pair-verify", m1).body)
        assertEquals(2, m2.getValue(6).single().toInt())
        assertFalse(session.pairVerify.isVerified)
        val receiverKey = m2.getValue(3)
        val shared = AirPlayCrypto.x25519Shared(ephemeral.privateKey, receiverKey)
        val encryptionKey = AirPlayCrypto.hkdfSha512(shared,
            "Pair-Verify-Encrypt-Salt".toByteArray(Charsets.US_ASCII),
            "Pair-Verify-Encrypt-Info".toByteArray(Charsets.US_ASCII))
        val signature = AirPlayCrypto.ed25519Sign(controller.privateKey,
            concatBytes(ephemeral.publicKey, controllerId, receiverKey))
        val sub = Tlv8Codec.encode(listOf(Tlv8Item(1, controllerId), Tlv8Item(10, signature)))
        val m3 = Tlv8Codec.encode(listOf(Tlv8Item(6, byteArrayOf(3)), Tlv8Item(5,
            AirPlayCrypto.chachaSeal(encryptionKey, AirPlayCrypto.nonceLabel("PV-Msg03"), sub))))
        val m4 = Tlv8Codec.decode(request(session, "POST", "/pair-verify", m3).body)
        if (saved) {
            assertEquals(4, m4.getValue(6).single().toInt())
            assertFalse(m4.containsKey(7))
            assertTrue(session.pairVerify.isVerified)
        } else {
            assertTrue(m4.containsKey(7))
            assertFalse(session.pairVerify.isVerified)
        }
        return session.pairVerify.isVerified
    }
}
