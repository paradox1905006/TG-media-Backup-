package com.dparadox.tgbackup.data

import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * AES-256-GCM helpers. The stored key format is unchanged from earlier
 * versions: the first 32 ASCII characters of the key string are used
 * directly as the 32-byte AES key, so keys generated/imported by older
 * builds keep decrypting existing backups.
 */
object EncryptionUtils {
    private const val ALGORITHM = "AES/GCM/NoPadding"
    private const val TAG_LENGTH_BIT = 128
    private const val IV_LENGTH_BYTE = 12

    /** Bytes added by [encrypt]: 12-byte IV prefix + 16-byte GCM tag. */
    const val ENCRYPTION_OVERHEAD_BYTES = IV_LENGTH_BYTE + 16

    fun sha256(data: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256")
        return digest.digest(data).joinToString("") { "%02x".format(it) }
    }

    /** Streaming SHA-256 so large restored files are never held in RAM. */
    fun sha256(input: InputStream): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(65_536)
        while (true) {
            val read = input.read(buffer)
            if (read == -1) break
            if (read > 0) digest.update(buffer, 0, read)
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun keySpec(keyString: String): SecretKeySpec {
        val trimmed = keyString.trim()
        require(trimmed.length >= 32) {
            "Encryption key is too short. Enter the full 32-character (or longer) key from your old device."
        }
        val keyChars = trimmed.substring(0, 32)
        require(keyChars.all { it.code in 33..126 }) {
            "Encryption key contains invalid characters. Copy the exact key from your old device, with no spaces."
        }
        return SecretKeySpec(keyChars.toByteArray(Charsets.UTF_8), "AES")
    }

    fun encrypt(data: ByteArray, keyString: String): ByteArray {
        val iv = ByteArray(IV_LENGTH_BYTE)
        SecureRandom().nextBytes(iv)
        val cipher = Cipher.getInstance(ALGORITHM)
        cipher.init(Cipher.ENCRYPT_MODE, keySpec(keyString), GCMParameterSpec(TAG_LENGTH_BIT, iv))
        return iv + cipher.doFinal(data)
    }

    fun decrypt(encryptedData: ByteArray, keyString: String): ByteArray {
        require(encryptedData.size > ENCRYPTION_OVERHEAD_BYTES) {
            "Encrypted data is too short to be valid."
        }
        val iv = encryptedData.copyOfRange(0, IV_LENGTH_BYTE)
        val ciphertext = encryptedData.copyOfRange(IV_LENGTH_BYTE, encryptedData.size)
        val cipher = Cipher.getInstance(ALGORITHM)
        cipher.init(Cipher.DECRYPT_MODE, keySpec(keyString), GCMParameterSpec(TAG_LENGTH_BIT, iv))
        return cipher.doFinal(ciphertext)
    }

    /**
     * Streaming version of [encrypt]: writes IV + ciphertext + tag to
     * [output] without loading the whole input into memory. Neither stream
     * is closed; the caller owns both.
     */
    fun encryptStream(input: InputStream, output: OutputStream, keyString: String) {
        val iv = ByteArray(IV_LENGTH_BYTE)
        SecureRandom().nextBytes(iv)
        output.write(iv)
        val cipher = Cipher.getInstance(ALGORITHM)
        cipher.init(Cipher.ENCRYPT_MODE, keySpec(keyString), GCMParameterSpec(TAG_LENGTH_BIT, iv))
        val buffer = ByteArray(65_536)
        while (true) {
            val read = input.read(buffer)
            if (read == -1) break
            if (read > 0) {
                val out = cipher.update(buffer, 0, read)
                if (out != null && out.isNotEmpty()) output.write(out)
            }
        }
        val tail = cipher.doFinal()
        if (tail.isNotEmpty()) output.write(tail)
        output.flush()
    }

    /**
     * Streaming version of [decrypt]. Throws (AEADBadTagException) at the
     * end if the key is wrong or the data was tampered with; callers must
     * only use [output]'s content after this returns normally, and should
     * verify the SHA-256 of the result before saving it anywhere visible.
     */
    fun decryptStream(input: InputStream, output: OutputStream, keyString: String) {
        val iv = ByteArray(IV_LENGTH_BYTE)
        var offset = 0
        while (offset < IV_LENGTH_BYTE) {
            val read = input.read(iv, offset, IV_LENGTH_BYTE - offset)
            if (read == -1) throw IllegalArgumentException("Encrypted data is too short to be valid.")
            offset += read
        }
        val cipher = Cipher.getInstance(ALGORITHM)
        cipher.init(Cipher.DECRYPT_MODE, keySpec(keyString), GCMParameterSpec(TAG_LENGTH_BIT, iv))
        val buffer = ByteArray(65_536)
        while (true) {
            val read = input.read(buffer)
            if (read == -1) break
            if (read > 0) {
                val out = cipher.update(buffer, 0, read)
                if (out != null && out.isNotEmpty()) output.write(out)
            }
        }
        val tail = cipher.doFinal()
        if (tail.isNotEmpty()) output.write(tail)
        output.flush()
    }
}
