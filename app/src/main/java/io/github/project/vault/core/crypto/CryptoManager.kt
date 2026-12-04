package io.github.project.vault.core.crypto

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

object CryptoManager {
    private const val MAGIC_HEADER = "VAULT1"
    private const val ITERATIONS = 65536
    private const val KEY_LENGTH_BITS = 256
    private const val SALT_LENGTH_BYTES = 16
    private const val IV_LENGTH_BYTES = 12
    private const val TAG_LENGTH_BITS = 128
    private const val HEADER_LENGTH = 6 + SALT_LENGTH_BYTES + IV_LENGTH_BYTES
    private const val BUFFER_SIZE = 64 * 1024

    private val secureRandom = SecureRandom()

    /**
     * Encrypts to a temporary file and renames on success, so a failure never leaves a
     * truncated archive carrying a valid magic header.
     */
    suspend fun encryptFile(
        sourceFile: File,
        destinationFile: File,
        password: String,
        onProgress: (Float) -> Unit = {}
    ) = withContext(Dispatchers.IO) {
        val tempFile = File(destinationFile.absolutePath + ".tmp")
        tempFile.delete()
        try {
            val salt = ByteArray(SALT_LENGTH_BYTES).also { secureRandom.nextBytes(it) }
            val iv = ByteArray(IV_LENGTH_BYTES).also { secureRandom.nextBytes(it) }

            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, deriveKey(password, salt), GCMParameterSpec(TAG_LENGTH_BITS, iv))

            val totalBytes = sourceFile.length().coerceAtLeast(1L)
            var processedBytes = 0L

            FileOutputStream(tempFile).use { fos ->
                fos.write(MAGIC_HEADER.toByteArray(Charsets.US_ASCII))
                fos.write(salt)
                fos.write(iv)

                FileInputStream(sourceFile).use { fis ->
                    val buffer = ByteArray(BUFFER_SIZE)
                    while (true) {
                        val read = fis.read(buffer)
                        if (read == -1) break
                        // update() rather than CipherOutputStream: the stream wrapper
                        // swallows BadPaddingException, which hides GCM tag failures.
                        val out = cipher.update(buffer, 0, read)
                        if (out != null && out.isNotEmpty()) fos.write(out)
                        processedBytes += read
                        onProgress((processedBytes.toFloat() / totalBytes).coerceIn(0f, 1f))
                    }
                }

                val tail = cipher.doFinal()
                if (tail != null && tail.isNotEmpty()) fos.write(tail)
                fos.flush()
                fos.fd.sync()
            }

            if (destinationFile.exists()) destinationFile.delete()
            if (!tempFile.renameTo(destinationFile)) {
                throw IllegalStateException("Could not finalize archive at ${destinationFile.absolutePath}")
            }
            onProgress(1f)
        } catch (e: Exception) {
            tempFile.delete()
            throw e
        }
    }

    /**
     * Decrypts via explicit update()/doFinal() so a bad auth tag surfaces as an exception
     * instead of returning plausible-looking garbage. Output is staged and renamed, and
     * nothing is written to [destinationFile] unless the tag verifies.
     */
    suspend fun decryptFile(
        sourceFile: File,
        destinationFile: File,
        password: String,
        onProgress: (Float) -> Unit = {}
    ) = withContext(Dispatchers.IO) {
        val tempFile = File(destinationFile.absolutePath + ".tmp")
        tempFile.delete()
        try {
            FileInputStream(sourceFile).use { fis ->
                val header = ByteArray(HEADER_LENGTH)
                var headerRead = 0
                while (headerRead < HEADER_LENGTH) {
                    val n = fis.read(header, headerRead, HEADER_LENGTH - headerRead)
                    if (n == -1) break
                    headerRead += n
                }
                if (headerRead < HEADER_LENGTH) {
                    throw IllegalArgumentException("Corrupted backup archive: header too short")
                }
                if (String(header, 0, MAGIC_HEADER.length, Charsets.US_ASCII) != MAGIC_HEADER) {
                    throw IllegalArgumentException("Invalid file format: missing AppVault magic header")
                }

                val salt = header.copyOfRange(MAGIC_HEADER.length, MAGIC_HEADER.length + SALT_LENGTH_BYTES)
                val iv = header.copyOfRange(MAGIC_HEADER.length + SALT_LENGTH_BYTES, HEADER_LENGTH)

                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, deriveKey(password, salt), GCMParameterSpec(TAG_LENGTH_BITS, iv))

                val totalBytes = (sourceFile.length() - HEADER_LENGTH).coerceAtLeast(1L)
                var processedBytes = 0L

                FileOutputStream(tempFile).use { fos ->
                    val buffer = ByteArray(BUFFER_SIZE)
                    while (true) {
                        val read = fis.read(buffer)
                        if (read == -1) break
                        val out = cipher.update(buffer, 0, read)
                        if (out != null && out.isNotEmpty()) fos.write(out)
                        processedBytes += read
                        onProgress((processedBytes.toFloat() / totalBytes).coerceIn(0f, 1f))
                    }

                    // Throws AEADBadTagException when the archive was truncated, altered,
                    // or the password is wrong. This check used to be swallowed silently.
                    val tail = cipher.doFinal()
                    if (tail != null && tail.isNotEmpty()) fos.write(tail)
                    fos.flush()
                    fos.fd.sync()
                }
            }

            if (destinationFile.exists()) destinationFile.delete()
            if (!tempFile.renameTo(destinationFile)) {
                throw IllegalStateException("Could not finalize plaintext at ${destinationFile.absolutePath}")
            }
            onProgress(1f)
        } catch (e: Exception) {
            // Never leave unauthenticated plaintext behind.
            tempFile.delete()
            destinationFile.delete()
            throw e
        }
    }

    private fun deriveKey(password: String, salt: ByteArray): SecretKeySpec {
        val spec = PBEKeySpec(password.toCharArray(), salt, ITERATIONS, KEY_LENGTH_BITS)
        try {
            val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            val keyBytes = factory.generateSecret(spec).encoded
            return SecretKeySpec(keyBytes, "AES")
        } finally {
            spec.clearPassword()
        }
    }
}
