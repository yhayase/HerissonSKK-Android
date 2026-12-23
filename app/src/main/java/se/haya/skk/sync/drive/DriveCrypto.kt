package se.haya.skk.sync.drive

import java.security.GeneralSecurityException
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

class DriveAuthException : Exception()
class DriveDataException : Exception()
class DriveKeyException : Exception()

internal object DriveCrypto {
    private const val IV_BYTES = 12
    private const val TAG_BITS = 128
    private const val KEY_BYTES = 32
    private const val TRANSFORMATION = "AES/GCM/NoPadding"

    fun generate(): String = encode(ByteArray(KEY_BYTES).also(SecureRandom()::nextBytes))

    fun encode(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    fun decode(text: String): ByteArray = try {
        Base64.getUrlDecoder().decode(text)
    } catch (_: IllegalArgumentException) {
        throw DriveKeyException()
    }

    fun recoveryKey(generated: String?, entered: String): SecretKey {
        val text = entered.trim()
        if (generated != null && generated != text) throw DriveKeyException()
        val bytes = decode(text)
        if (bytes.size != KEY_BYTES || encode(bytes) != text) throw DriveKeyException()
        return SecretKeySpec(bytes, "AES")
    }

    // Android Keystore にも対応するため、暗号化時の IV はプロバイダーに生成させます。
    fun seal(key: SecretKey, label: String, bytes: ByteArray): ByteArray = withCipher {
        init(Cipher.ENCRYPT_MODE, key)
        updateAAD(label.toByteArray())
        if (iv.size != IV_BYTES) throw DriveKeyException()
        iv + doFinal(bytes)
    }

    fun unseal(key: SecretKey, label: String, bytes: ByteArray): ByteArray = withCipher {
        if (bytes.size < IV_BYTES + TAG_BITS / 8) throw DriveKeyException()
        init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, bytes, 0, IV_BYTES))
        updateAAD(label.toByteArray())
        doFinal(bytes, IV_BYTES, bytes.size - IV_BYTES)
    }

    private fun withCipher(action: Cipher.() -> ByteArray): ByteArray = try {
        Cipher.getInstance(TRANSFORMATION).action()
    } catch (_: GeneralSecurityException) {
        throw DriveKeyException()
    }
}
