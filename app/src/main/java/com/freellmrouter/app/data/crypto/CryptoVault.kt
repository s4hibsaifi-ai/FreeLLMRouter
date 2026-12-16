package com.freellmrouter.app.data.crypto

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.net.URI
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

interface SecretCipher {
    fun encrypt(plain: String): String
    fun decrypt(encoded: String): String
}

class AesGcmSecretCipher(keyBytes: ByteArray) : SecretCipher {
    private val key: SecretKey = SecretKeySpec(keyBytes.copyOf(32), "AES")
    private val random = SecureRandom()

    override fun encrypt(plain: String): String {
        val iv = ByteArray(12).also { random.nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
        val ciphertext = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        val enc = Base64.getEncoder()
        return "${enc.encodeToString(iv)}:${enc.encodeToString(ciphertext)}"
    }

    override fun decrypt(encoded: String): String {
        val parts = encoded.split(':', limit = 2)
        require(parts.size == 2) { "Malformed encrypted secret" }
        val dec = Base64.getDecoder()
        val iv = dec.decode(parts[0])
        val ciphertext = dec.decode(parts[1])
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
        return String(cipher.doFinal(ciphertext), Charsets.UTF_8)
    }
}

class AndroidKeyStoreCipher(
    private val alias: String = "freellmrouter_vault_v1"
) : SecretCipher {
    private fun getOrCreateKey(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val existing = ks.getKey(alias, null) as? SecretKey
        if (existing != null) return existing
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        val spec = KeyGenParameterSpec.Builder(
            alias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        gen.init(spec)
        return gen.generateKey()
    }

    @Synchronized
    override fun encrypt(plain: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val ciphertext = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        val enc = Base64.getEncoder()
        return "${enc.encodeToString(cipher.iv)}:${enc.encodeToString(ciphertext)}"
    }

    @Synchronized
    override fun decrypt(encoded: String): String {
        val parts = encoded.split(':', limit = 2)
        require(parts.size == 2) { "Malformed encrypted secret" }
        val dec = Base64.getDecoder()
        val iv = dec.decode(parts[0])
        val ciphertext = dec.decode(parts[1])
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(128, iv))
        return String(cipher.doFinal(ciphertext), Charsets.UTF_8)
    }
}

object TokenHasher {
    private val random = SecureRandom()

    fun sha256Hex(raw: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    fun generateUnifiedToken(): String {
        val bytes = ByteArray(18).also { random.nextBytes(it) }
        return "freellmapi-" + bytes.joinToString("") { "%02x".format(it) }
    }

    fun maskHint(raw: String): String {
        val trimmed = raw.trim()
        return if (trimmed.length <= 4) trimmed else trimmed.takeLast(4)
    }
}

object KeyValidator {
    fun validateKeyForPlatform(platform: com.freellmrouter.app.domain.model.Platform, key: String): String? {
        val trimmed = key.trim()
        if (trimmed.isEmpty() && (platform.keylessSupported || platform == com.freellmrouter.app.domain.model.Platform.CUSTOM)) {
            return null
        }
        return validatePrintableAsciiKey(trimmed)
    }

    fun validatePrintableAsciiKey(key: String): String? {
        val trimmed = key.trim()
        if (trimmed.isEmpty()) return "API key cannot be empty."
        for (i in trimmed.indices) {
            val code = trimmed.codePointAt(i)
            if (code < 0x21 || code > 0x7E) {
                val kind = if (code > 0x7E) "non-ASCII" else "whitespace/control"
                val hex = code.toString(16).uppercase().padStart(4, '0')
                return "Invalid API key: contains $kind character at index $i (U+$hex). Remove hidden whitespace or ellipsis characters."
            }
        }
        return null
    }

    fun validateCustomBaseUrl(url: String): String? {
        val trimmed = url.trim()
        if (trimmed.isEmpty()) return "Base URL cannot be empty."
        val uri = try {
            URI(trimmed)
        } catch (e: Exception) {
            return "Invalid URL syntax: ${e.message}"
        }
        val scheme = uri.scheme?.lowercase()
        if (scheme != "http" && scheme != "https") {
            return "Base URL scheme must be http or https (found '${scheme ?: "none"}')."
        }
        val host = uri.host?.lowercase()?.takeIf { it.isNotBlank() }
            ?: return "Base URL must include a valid host."
        if (host == "169.254.169.254" || host.startsWith("169.254.")) {
            return "Link-local metadata hosts (169.254.x.x) are blocked."
        }
        return null
    }
}

@Serializable
data class BackupKeyEntry(
    val platform: String,
    val label: String,
    val apiKey: String,
    val baseUrl: String? = null,
    val enabled: Boolean = true
)

@Serializable
data class BackupPayload(
    val version: Int = 1,
    val exportedAtMs: Long,
    val keys: List<BackupKeyEntry> = emptyList(),
    val aliases: Map<String, String> = emptyMap(),
    val settings: Map<String, String> = emptyMap()
)

@Serializable
private data class EncryptedBackupEnvelope(
    val v: Int = 1,
    val salt: String,
    val payload: String
)

object VaultBackupCodec {
    private val json = Json { ignoreUnknownKeys = true }
    private val random = SecureRandom()

    private fun deriveKey(passphrase: String, salt: ByteArray): ByteArray {
        val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
        val spec = PBEKeySpec(passphrase.toCharArray(), salt, 120_000, 256)
        return factory.generateSecret(spec).encoded
    }

    fun exportEncrypted(passphrase: String, payload: BackupPayload): String {
        require(passphrase.isNotEmpty()) { "Backup passphrase must not be empty" }
        val salt = ByteArray(16).also { random.nextBytes(it) }
        val cipher = AesGcmSecretCipher(deriveKey(passphrase, salt))
        val encodedPayload = cipher.encrypt(json.encodeToString(payload))
        return json.encodeToString(
            EncryptedBackupEnvelope(
                v = 1,
                salt = Base64.getEncoder().encodeToString(salt),
                payload = encodedPayload
            )
        )
    }

    fun importEncrypted(passphrase: String, blob: String): BackupPayload {
        require(passphrase.isNotEmpty()) { "Backup passphrase must not be empty" }
        val envelope = json.decodeFromString<EncryptedBackupEnvelope>(blob)
        val salt = Base64.getDecoder().decode(envelope.salt)
        val cipher = AesGcmSecretCipher(deriveKey(passphrase, salt))
        val decrypted = cipher.decrypt(envelope.payload)
        return json.decodeFromString<BackupPayload>(decrypted)
    }
}
