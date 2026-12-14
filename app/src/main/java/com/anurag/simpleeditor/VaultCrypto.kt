package com.anurag.simpleeditor

import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * Encrypted file format (.sev):
 *
 *   v2 (written by this version):
 *   "SEV1" (4) | version=2 (1) | PBKDF2 iterations (4) | salt (16) | IV (12) |
 *   ciphertext length (4) | AES-256-GCM ciphertext + 16-byte auth tag | [ignored]
 *
 *   v1 (still readable): same, but without the length field; the ciphertext
 *   runs to the end of the file.
 *
 * - Key = PBKDF2-HMAC-SHA256(password, salt, iterations), 256 bits.
 * - The whole header (including the length) is authenticated as GCM
 *   additional data, so any tampering makes decryption fail.
 * - Because v2 stores the ciphertext length, bytes after the ciphertext are
 *   ignored. That makes it safe to save on storage (some cloud apps) that can
 *   overwrite a file but can't shorten it: old leftover bytes at the end are
 *   still-encrypted junk and are never read.
 * - A fresh random IV is used for every save.
 *
 * Only standard Android/Java crypto is used; no third-party code.
 */
object VaultCrypto {

    const val ITERATIONS = 600_000            // OWASP recommendation for PBKDF2-SHA256
    private const val VERSION_1: Byte = 1
    private const val VERSION_2: Byte = 2
    private val MAGIC = "SEV1".toByteArray(Charsets.US_ASCII)
    private const val SALT_LEN = 16
    private const val IV_LEN = 12
    private const val TAG_BITS = 128
    private const val TAG_LEN = TAG_BITS / 8
    private const val KEY_BITS = 256
    private const val HEADER_V1 = 4 + 1 + 4 + SALT_LEN + IV_LEN
    private const val HEADER_V2 = HEADER_V1 + 4

    private val random = SecureRandom()

    class Header(
        val iterations: Int,
        val salt: ByteArray,
        val iv: ByteArray,
        val headerLen: Int,
        val cipherLen: Int
    )

    fun isEncrypted(data: ByteArray): Boolean =
        data.size >= HEADER_V1 && (0 until 4).all { data[it] == MAGIC[it] }

    fun newSalt(): ByteArray = ByteArray(SALT_LEN).also { random.nextBytes(it) }

    /** Slow on purpose (~1 s). Call from a background thread. Does not wipe [password]. */
    fun deriveKey(password: CharArray, salt: ByteArray, iterations: Int): ByteArray {
        val spec = PBEKeySpec(password, salt, iterations, KEY_BITS)
        try {
            return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
                .generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
    }

    fun readHeader(data: ByteArray): Header {
        if (!isEncrypted(data)) throw GeneralSecurityException("Not an encrypted file")
        val buf = ByteBuffer.wrap(data)
        buf.position(4)
        val version = buf.get()
        val headerLen = when (version) {
            VERSION_1 -> HEADER_V1
            VERSION_2 -> HEADER_V2
            else -> throw GeneralSecurityException("Unsupported file version $version")
        }
        if (data.size < headerLen + TAG_LEN) throw GeneralSecurityException("File is truncated")
        val iterations = buf.int
        if (iterations < 100_000 || iterations > 10_000_000) {
            throw GeneralSecurityException("Corrupted file header")
        }
        val salt = ByteArray(SALT_LEN).also { buf.get(it) }
        val iv = ByteArray(IV_LEN).also { buf.get(it) }
        val cipherLen = if (version == VERSION_2) buf.int else data.size - headerLen
        if (cipherLen < TAG_LEN || cipherLen > data.size - headerLen) {
            throw GeneralSecurityException("File is truncated or damaged")
        }
        return Header(iterations, salt, iv, headerLen, cipherLen)
    }

    fun encrypt(plain: ByteArray, key: ByteArray, salt: ByteArray, iterations: Int): ByteArray {
        val iv = ByteArray(IV_LEN).also { random.nextBytes(it) }
        val cipherLen = plain.size + TAG_LEN
        val header = ByteBuffer.allocate(HEADER_V2)
            .put(MAGIC).put(VERSION_2).putInt(iterations).put(salt).put(iv).putInt(cipherLen)
            .array()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BITS, iv))
        cipher.updateAAD(header)
        val body = cipher.doFinal(plain)
        check(body.size == cipherLen)
        return header + body
    }

    /** Throws AEADBadTagException on a wrong password or a damaged/tampered file. */
    fun decrypt(data: ByteArray, key: ByteArray): ByteArray {
        val h = readHeader(data)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BITS, h.iv))
        cipher.updateAAD(data, 0, h.headerLen)
        return cipher.doFinal(data, h.headerLen, h.cipherLen)
    }
}
