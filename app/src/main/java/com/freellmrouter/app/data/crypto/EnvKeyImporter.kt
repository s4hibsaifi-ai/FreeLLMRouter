package com.freellmrouter.app.data.crypto

import com.freellmrouter.app.domain.model.Platform

data class ParsedEnvKey(
    val keyName: String,
    val keyValue: String,
    val detectedPlatform: Platform?,
    val hint: String,
    val validationError: String?,
    val isDuplicate: Boolean
)

object EnvKeyImporter {
    private val nameMapping = listOf(
        "GEMINI" to Platform.GOOGLE,
        "GOOGLE" to Platform.GOOGLE,
        "GROQ" to Platform.GROQ,
        "CEREBRAS" to Platform.CEREBRAS,
        "OPENROUTER" to Platform.OPENROUTER,
        "MISTRAL" to Platform.MISTRAL,
        "NVIDIA" to Platform.NVIDIA,
        "NIM" to Platform.NVIDIA,
        "CLOUDFLARE" to Platform.CLOUDFLARE,
        "CF_API" to Platform.CLOUDFLARE,
        "COHERE" to Platform.COHERE,
        "HUGGINGFACE" to Platform.HUGGINGFACE,
        "HF_TOKEN" to Platform.HUGGINGFACE,
        "HF_API" to Platform.HUGGINGFACE,
        "OLLAMA" to Platform.OLLAMA,
        "POLLINATIONS" to Platform.POLLINATIONS,
        "ZHIPU" to Platform.ZHIPU,
        "ZAI" to Platform.ZHIPU,
        "LLM7" to Platform.LLM7,
        "AIHORDE" to Platform.AIHORDE,
        "OVH" to Platform.OVH,
        "KILO" to Platform.KILO,
        "SILICONFLOW" to Platform.SILICONFLOW,
        "REQUESTY" to Platform.REQUESTY,
        "ROUTEWAY" to Platform.ROUTEWAY,
        "SAMBANOVA" to Platform.SAMBANOVA,
        "FIREWORKS" to Platform.FIREWORKS,
        "TOGETHER" to Platform.TOGETHER,
        "DEEPINFRA" to Platform.DEEPINFRA,
        "DEEPSEEK" to Platform.DEEPSEEK,
        "SCALEWAY" to Platform.SCALEWAY,
        "NEBIUS" to Platform.NEBIUS,
        "HYPERBOLIC" to Platform.HYPERBOLIC,
        "NOVITA" to Platform.NOVITA,
        "DASHSCOPE" to Platform.ALIBABA,
        "MODELSCOPE" to Platform.MODELSCOPE,
        "CHUTES" to Platform.CHUTES
    )

    private fun detectPlatform(name: String, value: String): Platform? {
        val upperName = name.uppercase()
        nameMapping.firstOrNull { (token, _) -> token in upperName }?.let { return it.second }
        return when {
            value.startsWith("gsk_") -> Platform.GROQ
            value.startsWith("AIza") -> Platform.GOOGLE
            value.startsWith("sk-or-") -> Platform.OPENROUTER
            value.startsWith("nvapi-") -> Platform.NVIDIA
            value.startsWith("hf_") -> Platform.HUGGINGFACE
            value.startsWith("csk-") -> Platform.CEREBRAS
            else -> null
        }
    }

    fun preview(rawText: String, existingHints: Set<String> = emptySet()): List<ParsedEnvKey> {
        val results = mutableListOf<ParsedEnvKey>()
        for (rawLine in rawText.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            val stripped = if (line.startsWith("export ")) line.removePrefix("export ").trim() else line
            val eqIdx = stripped.indexOf('=')
            if (eqIdx <= 0) continue

            val keyName = stripped.substring(0, eqIdx).trim()
            if (keyName.endsWith("_URL") || keyName.endsWith("_HOST") || keyName.endsWith("_PORT")) continue

            var keyValue = stripped.substring(eqIdx + 1).trim()
            if ((keyValue.startsWith("\"") && keyValue.endsWith("\"") && keyValue.length >= 2) ||
                (keyValue.startsWith("'") && keyValue.endsWith("'") && keyValue.length >= 2)
            ) {
                keyValue = keyValue.substring(1, keyValue.length - 1)
            }
            if (keyValue.isEmpty()) continue

            val validationError = KeyValidator.validatePrintableAsciiKey(keyValue)
            val hint = TokenHasher.maskHint(keyValue)
            results += ParsedEnvKey(
                keyName = keyName,
                keyValue = keyValue,
                detectedPlatform = detectPlatform(keyName, keyValue),
                hint = hint,
                validationError = validationError,
                isDuplicate = hint in existingHints
            )
        }
        return results
    }
}
