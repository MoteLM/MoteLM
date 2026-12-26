package dev.bicycle.app.pairing

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PairingEnvelopeTest {
    @Test
    fun encodesAndDecodesCiphertextEnvelope() {
        val iv = byteArrayOf(1, 2, 3, 4)
        val ciphertext = byteArrayOf(9, 8, 7, 6, 5)
        val encoded = PairingEnvelope.encode(iv, ciphertext)

        assertTrue(PairingEnvelope.isEncrypted(encoded))
        val decoded = PairingEnvelope.decode(encoded)
        assertNotNull(decoded)
        assertArrayEquals(iv, decoded!!.first)
        assertArrayEquals(ciphertext, decoded.second)
    }

    @Test
    fun rejectsLegacyPlaintextAndMalformedEnvelopes() {
        assertFalse(PairingEnvelope.isEncrypted("plain-secret"))
        assertNull(PairingEnvelope.decode("plain-secret"))
        assertNull(PairingEnvelope.decode("enc:v1:"))
        assertNull(PairingEnvelope.decode("enc:v1:only-iv"))
        assertNull(PairingEnvelope.decode("enc:v1:!!!:!!!"))
        assertEquals("enc:v1:", PairingEnvelope.PREFIX)
    }
}
