package com.freellmrouter.app.domain.pipeline

import com.freellmrouter.app.domain.model.ChatMessage
import java.util.Locale

enum class CompressionMode(val level: Int, val wireName: String) {
    OFF(0, "off"),
    LOSSLESS(1, "lossless"),
    STANDARD(2, "standard"),
    AGGRESSIVE(3, "aggressive");

    companion object {
        fun parse(raw: String?): CompressionMode? = when (raw?.trim()?.lowercase(Locale.ROOT)) {
            "off" -> OFF
            "lossless" -> LOSSLESS
            "standard" -> STANDARD
            "aggressive" -> AGGRESSIVE
            else -> null
        }
    }
}

data class CompressionResult(
    val messages: List<ChatMessage>,
    val effectiveMode: CompressionMode,
    val savedTokensEstimate: Int,
    val headerValue: String?
)

object PromptCompressor {
    private val ansiRegex = Regex("\u001B\\[[0-9;]*[A-Za-z]")
    private val urlRegex = Regex("https?://[^\\s)\"'<>]+")
    private val numberRegex = Regex("\\b\\d+(?:\\.\\d+)?\\b")
    private val jsonKeyRegex = Regex("\"([A-Za-z0-9_.-]+)\"\\s*:")
    private val fenceRegex = Regex("```[A-Za-z0-9_+-]*")
    private val criticalLineRegex = Regex("(?i).*\\b(error|fatal|exception|failed|must|never|forbidden)\\b.*")

    fun resolveEffectiveMode(configured: CompressionMode, headerOverride: String?): CompressionMode {
        if (configured == CompressionMode.OFF) return CompressionMode.OFF
        val raw = headerOverride?.trim()?.lowercase(Locale.ROOT)
        if (raw.isNullOrEmpty() || raw == "on") return configured
        val requested = CompressionMode.parse(raw) ?: return configured
        return if (requested.level <= configured.level) requested else configured
    }

    fun compress(
        messages: List<ChatMessage>,
        configured: CompressionMode,
        headerOverride: String? = null
    ): CompressionResult {
        val mode = resolveEffectiveMode(configured, headerOverride)
        if (mode == CompressionMode.OFF || messages.isEmpty()) {
            return CompressionResult(messages, mode, 0, null)
        }

        val seenLongBlocks = mutableSetOf<String>()
        var originalChars = 0
        var finalChars = 0

        val outMessages = messages.mapIndexed { idx, msg ->
            val origText = msg.content ?: return@mapIndexed msg
            originalChars += origText.length

            val candidate = runCatching {
                var text = losslessPass(origText, seenLongBlocks)
                if (mode.level >= CompressionMode.STANDARD.level) {
                    text = standardPass(text, isToolLike = msg.role == "tool")
                }
                if (mode.level >= CompressionMode.AGGRESSIVE.level && idx < messages.size - 6) {
                    text = aggressiveTurnCondense(text)
                }
                text
            }.getOrDefault(origText)

            val accepted = if (candidate.length < origText.length && passesFidelityGate(origText, candidate)) {
                candidate
            } else {
                origText
            }
            finalChars += accepted.length
            if (accepted == origText) msg else msg.copy(content = accepted)
        }

        val savedTokens = ((originalChars - finalChars).coerceAtLeast(0)) / 4
        val header = "${mode.wireName}; saved~=$savedTokens"
        return CompressionResult(outMessages, mode, savedTokens, header)
    }

    private fun losslessPass(input: String, seenBlocks: MutableSet<String>): String {
        val normalized = input.lines().joinToString("\n") { it.trimEnd() }
            .replace(Regex("\n{3,}"), "\n\n")
        val paragraphs = normalized.split("\n\n")
        val out = paragraphs.map { block ->
            if (block.length >= 120 && !seenBlocks.add(block)) {
                "[repeated block omitted]"
            } else {
                block
            }
        }
        return out.joinToString("\n\n")
    }

    private fun standardPass(input: String, isToolLike: Boolean): String {
        val noAnsi = ansiRegex.replace(input, "")
        val lines = noAnsi.lines()
        if (!isToolLike && lines.size <= 35) return noAnsi
        if (lines.size <= 20) return noAnsi

        val kept = linkedSetOf<Int>()
        for (i in 0 until minOf(6, lines.size)) kept += i
        for (i in maxOf(0, lines.size - 8) until lines.size) kept += i
        lines.forEachIndexed { idx, line ->
            if (criticalLineRegex.matches(line) || urlRegex.containsMatchIn(line) || fenceRegex.containsMatchIn(line)) {
                kept += idx
            }
        }
        val sorted = kept.sorted()
        val sb = StringBuilder()
        var prev = -1
        for (i in sorted) {
            if (prev != -1 && i > prev + 1) {
                sb.appendLine("... [${i - prev - 1} lines omitted] ...")
            }
            sb.appendLine(lines[i])
            prev = i
        }
        return sb.toString().trimEnd()
    }

    private fun aggressiveTurnCondense(input: String): String {
        if (input.length <= 600) return input
        val lines = input.lines()
        if (lines.size <= 12) return input
        val preserved = lines.filterIndexed { idx, l ->
            idx < 4 || idx >= lines.size - 4 || criticalLineRegex.matches(l) ||
                urlRegex.containsMatchIn(l) || fenceRegex.containsMatchIn(l)
        }
        return preserved.joinToString("\n")
    }

    fun passesFidelityGate(original: String, candidate: String): Boolean {
        if (candidate.length > original.length) return false

        val origFences = fenceRegex.findAll(original).map { it.value }.toList()
        val candFences = fenceRegex.findAll(candidate).map { it.value }.toList()
        if (origFences != candFences) return false

        for (url in urlRegex.findAll(original).map { it.value }) {
            if (!candidate.contains(url)) return false
        }
        for (num in numberRegex.findAll(original).map { it.value }.distinct()) {
            if (!candidate.contains(num)) return false
        }
        for (line in original.lines()) {
            val trimmed = line.trim()
            if (trimmed.isNotEmpty() && criticalLineRegex.matches(trimmed) && !candidate.contains(trimmed)) {
                return false
            }
        }

        val origKeys = jsonKeyRegex.findAll(original).map { it.groupValues[1] }.toSet()
        if (origKeys.isNotEmpty()) {
            val candKeys = jsonKeyRegex.findAll(candidate).map { it.groupValues[1] }.toSet()
            val keptCount = origKeys.count { it in candKeys }
            if (keptCount * 10 < origKeys.size * 9) return false
        }
        return true
    }
}
