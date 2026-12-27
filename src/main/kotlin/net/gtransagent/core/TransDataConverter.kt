package net.gtransagent.core

import com.google.protobuf.InvalidProtocolBufferException
import net.gtransagent.grpc.ChapterResultBatch
import net.gtransagent.grpc.ChapterTranslatePayload
import net.gtransagent.grpc.LangItem
import net.gtransagent.grpc.ReaderChapterScope
import net.gtransagent.grpc.ResultItem
import org.apache.commons.codec.binary.Base64
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Thrown when payload decryption fails due to mismatched security key or corrupted ciphertext.
 */
class PayloadDecryptionException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

/**
 * Thrown when a decrypted payload cannot be parsed as a valid Protobuf message.
 */
class PayloadParseException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

/**
 * Convert and encrypt/decrypt Protobuf transport structures between client and GTransAgent.
 */
object TransDataConverter {
    private val logger: Logger = LoggerFactory.getLogger(this::class.java)

    private const val AES_MODE = "AES/CBC/PKCS5Padding"
    private const val IV_SIZE = 16
    private const val KEY_SIZE = 16

    /** Hard upper bound (2 MiB Base64 chars) on ChapterTranslateRequest.encryptedPayload to stay within gRPC 4 MiB frames. */
    const val MAX_ENCRYPTED_CHAPTER_PAYLOAD_CHARS = 2 * 1024 * 1024

    // Wire format: [16-byte IV] + [ciphertext]
    private fun encrypt(plaintext: ByteArray, keyStr: String): ByteArray {
        try {
            val key: ByteArray = keyStr.toByteArray(StandardCharsets.UTF_8)
            validateKey(key)
            val iv = generateSecureIv()

            val cipher = Cipher.getInstance(AES_MODE).apply {
                init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
            }

            return iv + cipher.doFinal(plaintext)
        } catch (e: Exception) {
            logger.error("encrypt error: ${e.message}", e)
            throw e
        }
    }

    // Wire format: [16-byte IV] + [ciphertext]
    private fun decrypt(encryptedData: ByteArray, keyStr: String): ByteArray {
        try {
            val key: ByteArray = keyStr.toByteArray(StandardCharsets.UTF_8)

            validateKey(key)
            require(encryptedData.size >= IV_SIZE) { "Invalid encrypted data" }

            val iv = encryptedData.copyOfRange(0, IV_SIZE)
            val ciphertext = encryptedData.copyOfRange(IV_SIZE, encryptedData.size)

            return Cipher.getInstance(AES_MODE).apply {
                init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
            }.doFinal(ciphertext)
        } catch (e: Exception) {
            logger.error("decrypt error: ${e.message}")
            throw e
        }
    }

    private fun generateSecureIv(): ByteArray {
        return ByteArray(IV_SIZE).apply { SecureRandom().nextBytes(this) }
    }

    private fun validateKey(key: ByteArray) {
        require(key.size == KEY_SIZE) {
            "Invalid key length: ${key.size} bytes (required: 16 bytes)"
        }
    }

    fun encryptResultData(items: List<ResultItem>): List<String> {
        return items.map {
            Base64.encodeBase64String(encrypt(it.toByteArray(), SecurityKeyAccessor.getSecurityKey()))
        }
    }

    fun encryptData(items: List<LangItem>): List<String> {
        return items.map {
            encryptData(it.toByteArray())
        }
    }

    fun encryptData(input: ByteArray): String {
        return Base64.encodeBase64String(
            encrypt(
                input, SecurityKeyAccessor.getSecurityKey()
            )
        )
    }

    fun decryptData(input: String): ByteArray {
        return decrypt(Base64.decodeBase64(input), SecurityKeyAccessor.getSecurityKey())
    }

    fun decryptData(items: List<String>): List<LangItem> {
        return items.map {
            if (it.isNotBlank()) {
                val bytes = decryptData(it)
                LangItem.parseFrom(bytes)
            } else {
                LangItem.getDefaultInstance()
            }
        }
    }

    fun decryptResultData(items: List<String>): List<ResultItem> {
        return items.map {
            if (it.isNotBlank()) {
                val bytes = decryptData(it)
                ResultItem.parseFrom(bytes)
            } else {
                ResultItem.getDefaultInstance()
            }
        }
    }

    fun encryptReaderScope(scope: ReaderChapterScope): String {
        return encryptData(scope.toByteArray())
    }

    @Throws(PayloadDecryptionException::class, PayloadParseException::class)
    fun decryptReaderScope(encrypted: String): ReaderChapterScope {
        val plainBytes = try {
            decryptData(encrypted)
        } catch (e: Exception) {
            throw PayloadDecryptionException("Failed to decrypt ReaderChapterScope", e)
        }
        return try {
            ReaderChapterScope.parseFrom(plainBytes)
        } catch (e: InvalidProtocolBufferException) {
            throw PayloadParseException("Failed to parse ReaderChapterScope", e)
        }
    }

    fun encryptChapterPayload(payload: ChapterTranslatePayload): String {
        return encryptData(payload.toByteArray())
    }

    @Throws(PayloadDecryptionException::class, PayloadParseException::class)
    fun decryptChapterPayload(encrypted: String): ChapterTranslatePayload {
        val plainBytes = try {
            decryptData(encrypted)
        } catch (e: Exception) {
            throw PayloadDecryptionException("Failed to decrypt ChapterTranslatePayload", e)
        }
        return try {
            ChapterTranslatePayload.parseFrom(plainBytes)
        } catch (e: InvalidProtocolBufferException) {
            throw PayloadParseException("Failed to parse ChapterTranslatePayload", e)
        }
    }

    fun encryptChapterResultBatch(batch: ChapterResultBatch): String {
        return encryptData(batch.toByteArray())
    }

    @Throws(PayloadDecryptionException::class, PayloadParseException::class)
    fun decryptChapterResultBatch(encrypted: String): ChapterResultBatch {
        val plainBytes = try {
            decryptData(encrypted)
        } catch (e: Exception) {
            throw PayloadDecryptionException("Failed to decrypt ChapterResultBatch", e)
        }
        return try {
            ChapterResultBatch.parseFrom(plainBytes)
        } catch (e: InvalidProtocolBufferException) {
            throw PayloadParseException("Failed to parse ChapterResultBatch", e)
        }
    }
}
