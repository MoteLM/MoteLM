package dev.bicycle.app.pairing

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** 配对密文信封的纯编码逻辑，便于单元测试。 */
internal object PairingEnvelope {
    const val PREFIX = "enc:v1:"
    private const val SEPARATOR = ':'

    fun isEncrypted(value: String?): Boolean = value?.startsWith(PREFIX) == true

    fun encode(iv: ByteArray, ciphertext: ByteArray): String {
        val encoder = Base64.getEncoder().withoutPadding()
        return PREFIX + encoder.encodeToString(iv) + SEPARATOR + encoder.encodeToString(ciphertext)
    }

    /** 返回 iv 与密文；不是合法信封时返回 null，兼容旧版明文值。 */
    fun decode(stored: String): Pair<ByteArray, ByteArray>? {
        if (!isEncrypted(stored)) return null
        val body = stored.removePrefix(PREFIX)
        val sep = body.indexOf(SEPARATOR)
        if (sep <= 0 || sep == body.lastIndex) return null
        return runCatching {
            val decoder = Base64.getDecoder()
            val iv = decoder.decode(body.substring(0, sep))
            val ciphertext = decoder.decode(body.substring(sep + 1))
            if (iv.isEmpty() || ciphertext.isEmpty()) null else iv to ciphertext
        }.getOrNull()
    }
}

/**
 * 使用 Android Keystore 中的 AES-GCM 密钥加解密配对敏感字段。
 *
 * 密钥不可导出且不随备份迁移；Keystore 异常时返回 null，由调用方决定回退策略。
 */
object PairingCrypto {
    private const val KEYSTORE = "AndroidKeyStore"
    private const val ALIAS = "bicycle_pairing_v1"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val TAG_BITS = 128

    fun encrypt(plain: String): String? {
        if (plain.isEmpty()) return plain
        return runCatching {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
            val ciphertext = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
            PairingEnvelope.encode(cipher.iv, ciphertext)
        }.getOrNull()
    }

    fun decrypt(stored: String): String? {
        if (stored.isEmpty()) return ""
        if (!PairingEnvelope.isEncrypted(stored)) return stored
        val (iv, ciphertext) = PairingEnvelope.decode(stored) ?: return null
        return runCatching {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(
                Cipher.DECRYPT_MODE,
                getOrCreateKey(),
                GCMParameterSpec(TAG_BITS, iv),
            )
            String(cipher.doFinal(ciphertext), Charsets.UTF_8)
        }.getOrNull()
    }

    private fun keyStore(): KeyStore =
        KeyStore.getInstance(KEYSTORE).apply { load(null) }

    private fun existingKey(): SecretKey? =
        runCatching { keyStore().getKey(ALIAS, null) as? SecretKey }.getOrNull()

    private fun getOrCreateKey(): SecretKey {
        existingKey()?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(
                ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true)
                .build(),
        )
        return generator.generateKey()
    }
}
