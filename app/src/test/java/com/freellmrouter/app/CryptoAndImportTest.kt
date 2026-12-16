package com.freellmrouter.app

import com.freellmrouter.app.data.crypto.AesGcmSecretCipher
import com.freellmrouter.app.data.crypto.BackupKeyEntry
import com.freellmrouter.app.data.crypto.BackupPayload
import com.freellmrouter.app.data.crypto.EnvKeyImporter
import com.freellmrouter.app.data.crypto.KeyValidator
import com.freellmrouter.app.data.crypto.VaultBackupCodec
import com.freellmrouter.app.domain.model.Platform
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CryptoAndImportTest {
    @Test
    fun aesGcmCipher_roundTripsWithFreshRandomIv() {
        val key = ByteArray(32) { (it + 1).toByte() }
        val cipher = AesGcmSecretCipher(key)
        val first = cipher.encrypt("gsk_secret_123")
        val second = cipher.encrypt("gsk_secret_123")
        assertNotEquals(first, second)
        assertEquals("gsk_secret_123", cipher.decrypt(first))
        assertEquals("gsk_secret_123", cipher.decrypt(second))
    }

    @Test
    fun keyValidator_rejectsNonAsciiAndControlCharsWithIndex() {
        val bad = "AIzaSy\u2026truncated"
        val err = KeyValidator.validatePrintableAsciiKey(bad)
        assertNotNull(err)
        assertTrue(err!!.contains("non-ASCII", ignoreCase = true))
        assertTrue(err.contains("6"))

        assertNull(KeyValidator.validatePrintableAsciiKey("AIzaSyValid123_abc-XYZ"))
        assertNotNull(KeyValidator.validatePrintableAsciiKey("   "))
        assertNull(KeyValidator.validateKeyForPlatform(Platform.CUSTOM, ""))
        assertNotNull(KeyValidator.validateKeyForPlatform(Platform.GROQ, ""))
    }

    @Test
    fun customUrlValidator_allowsHttpAndHttpsButRejectsUnsafeSchemesAndMetadata() {
        assertNull(KeyValidator.validateCustomBaseUrl("https://api.example.com/v1"))
        assertNull(KeyValidator.validateCustomBaseUrl("http://192.168.1.5:11434/v1"))
        assertNotNull(KeyValidator.validateCustomBaseUrl("javascript:alert(1)"))
        assertNotNull(KeyValidator.validateCustomBaseUrl("ftp://host/v1"))
        assertNotNull(KeyValidator.validateCustomBaseUrl("http://169.254.169.254/latest/meta-data"))
    }

    @Test
    fun envKeyImporter_detectsPlatformsDuplicatesAndInvalidChars() {
        val raw = """
            # comment line
            GROQ_API_KEY=gsk_abc123456
            export GEMINI_API_KEY="AIzaSyXYZ9999"
            BAD_KEY=sk-bad\u2026value
            OPENROUTER_KEY=sk-or-v1-99998888
            CUSTOM_URL=https://local/v1
        """.trimIndent().replace("\\u2026", "\u2026")

        val parsed = EnvKeyImporter.preview(raw, existingHints = setOf("8888"))
        val groq = parsed.first { it.keyName == "GROQ_API_KEY" }
        assertEquals(Platform.GROQ, groq.detectedPlatform)
        assertNull(groq.validationError)

        val gemini = parsed.first { it.keyName == "GEMINI_API_KEY" }
        assertEquals(Platform.GOOGLE, gemini.detectedPlatform)
        assertEquals("AIzaSyXYZ9999", gemini.keyValue)

        val bad = parsed.first { it.keyName == "BAD_KEY" }
        assertNotNull(bad.validationError)

        val dup = parsed.first { it.keyName == "OPENROUTER_KEY" }
        assertEquals(Platform.OPENROUTER, dup.detectedPlatform)
        assertTrue(dup.isDuplicate)

        assertTrue(parsed.none { it.keyName == "CUSTOM_URL" })
    }

    @Test
    fun vaultBackupCodec_roundTripsWithPassphraseAndFailsOnWrongPassphrase() {
        val payload = BackupPayload(
            exportedAtMs = 1700000000000L,
            keys = listOf(
                BackupKeyEntry(
                    platform = Platform.GROQ.id,
                    label = "Primary Groq",
                    apiKey = "gsk_live_secret_999",
                    baseUrl = null,
                    enabled = true
                )
            )
        )
        val blob = VaultBackupCodec.exportEncrypted("correct horse battery", payload)
        assertTrue(!blob.contains("gsk_live_secret_999"))

        val restored = VaultBackupCodec.importEncrypted("correct horse battery", blob)
        assertEquals(1, restored.keys.size)
        assertEquals("gsk_live_secret_999", restored.keys[0].apiKey)

        var failed = false
        try {
            VaultBackupCodec.importEncrypted("wrong passphrase", blob)
        } catch (_: Exception) {
            failed = true
        }
        assertTrue(failed)
    }
}
