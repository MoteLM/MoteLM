package dev.bicycle.app.pairing

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** 真机 Android Keystore 加密/解密回归。 */
@RunWith(AndroidJUnit4::class)
class PairingCryptoInstrumentedTest {
    @Test
    fun encryptsAndDecryptsWithAndroidKeystore() {
        val plain = "device-token-0123456789abcdef"
        val encrypted = PairingCrypto.encrypt(plain)
        assertNotNull(encrypted)
        encrypted!!
        assertTrue(PairingEnvelope.isEncrypted(encrypted))
        assertFalse(encrypted.contains(plain))
        assertEquals(plain, PairingCrypto.decrypt(encrypted))

        val second = PairingCrypto.encrypt(plain)
        assertNotNull(second)
        assertNotEquals(encrypted, second)
        assertEquals(plain, PairingCrypto.decrypt(second!!))
    }

    @Test
    fun toleratesLegacyPlaintextAndEmptyInput() {
        assertEquals("legacy-token", PairingCrypto.decrypt("legacy-token"))
        assertEquals("", PairingCrypto.decrypt(""))
    }
}
