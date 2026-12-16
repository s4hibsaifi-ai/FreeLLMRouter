package com.freellmrouter.app.ui.components

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color as AndroidColor
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.google.zxing.BarcodeFormat
import com.google.zxing.common.BitMatrix
import com.google.zxing.qrcode.QRCodeWriter
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

data class ClientSnippets(
    val claudeCode: String,
    val openAiPython: String,
    val curl: String,
    val geminiCli: String
)

object ClientPairingHelper {
    fun buildSnippets(v1BaseUrl: String, unifiedToken: String): ClientSnippets {
        val origin = v1BaseUrl.removeSuffix("/v1").removeSuffix("/")
        val claudeCode = """
            export ANTHROPIC_BASE_URL=$origin
            export ANTHROPIC_AUTH_TOKEN=$unifiedToken
            claude
        """.trimIndent()
        val openAiPython = """
            from openai import OpenAI
            client = OpenAI(base_url="$v1BaseUrl", api_key="$unifiedToken")
            resp = client.chat.completions.create(
                model="auto",
                messages=[{"role": "user", "content": "Hello!"}]
            )
            print(resp.choices[0].message.content)
        """.trimIndent()
        val curl = """
            curl $v1BaseUrl/chat/completions \
              -H "Authorization: Bearer $unifiedToken" \
              -H "Content-Type: application/json" \
              -d '{"model":"auto","messages":[{"role":"user","content":"hi"}]}'
        """.trimIndent()
        val geminiCli = """
            export GOOGLE_GEMINI_BASE_URL=$origin
            export GEMINI_API_KEY=$unifiedToken
            gemini
        """.trimIndent()
        return ClientSnippets(claudeCode, openAiPython, curl, geminiCli)
    }

    fun buildQrPayload(v1BaseUrl: String, unifiedToken: String): String =
        Json.encodeToString(
            buildJsonObject {
                put("url", JsonPrimitive(v1BaseUrl))
                put("apiKey", JsonPrimitive(unifiedToken))
            }
        )
}

object PortValidator {
    fun parseValidPort(raw: String): Int? =
        raw.trim().toIntOrNull()?.takeIf { it in 1024..65535 }
}

object QrEncoder {
    fun encodeMatrix(payload: String, sizePx: Int = 256): BitMatrix =
        QRCodeWriter().encode(payload, BarcodeFormat.QR_CODE, sizePx, sizePx)

    fun encodeBitmap(payload: String, sizePx: Int = 360): Bitmap {
        val matrix = encodeMatrix(payload, sizePx)
        val pixels = IntArray(sizePx * sizePx)
        for (y in 0 until sizePx) {
            val offset = y * sizePx
            for (x in 0 until sizePx) {
                pixels[offset + x] = if (matrix[x, y]) AndroidColor.BLACK else AndroidColor.WHITE
            }
        }
        return Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888).apply {
            setPixels(pixels, 0, sizePx, 0, 0, sizePx, sizePx)
        }
    }
}

@Composable
fun QrCodePreview(payload: String, modifier: Modifier = Modifier) {
    val bitmap = remember(payload) { QrEncoder.encodeBitmap(payload, 320).asImageBitmap() }
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(12.dp),
        color = androidx.compose.ui.graphics.Color.White,
        tonalElevation = 2.dp
    ) {
        Image(
            bitmap = bitmap,
            contentDescription = "LAN Server QR Pairing Code",
            modifier = Modifier.padding(10.dp).size(180.dp)
        )
    }
}

fun copyPlainText(context: Context, label: String, text: String) {
    val cm = context.getSystemService(ClipboardManager::class.java)
    cm?.setPrimaryClip(ClipData.newPlainText(label, text))
}

@Composable
fun CodeBlockCard(
    title: String,
    code: String,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    ) {
        Column(modifier = Modifier.padding(10.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(title, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                TextButton(onClick = { copyPlainText(context, title, code) }) {
                    Text("Copy")
                }
            }
            Text(
                text = code,
                fontFamily = FontFamily.Monospace,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.background.copy(alpha = 0.5f), RoundedCornerShape(6.dp))
                    .padding(8.dp)
                    .horizontalScroll(rememberScrollState())
            )
        }
    }
}

@Composable
fun FormattedChatContent(text: String, modifier: Modifier = Modifier) {
    val segments = remember(text) { splitMarkdownCodeBlocks(text) }
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        segments.forEach { (isCode, lang, body) ->
            if (isCode) {
                CodeBlockCard(title = lang.ifBlank { "code" }, code = body)
            } else if (body.isNotBlank()) {
                Text(body, style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
}

private fun splitMarkdownCodeBlocks(raw: String): List<Triple<Boolean, String, String>> {
    val regex = Regex("```([A-Za-z0-9_+-]*)\\n([\\s\\S]*?)```")
    val out = mutableListOf<Triple<Boolean, String, String>>()
    var cursor = 0
    for (m in regex.findAll(raw)) {
        if (m.range.first > cursor) {
            out += Triple(false, "", raw.substring(cursor, m.range.first).trim())
        }
        out += Triple(true, m.groupValues[1], m.groupValues[2].trimEnd())
        cursor = m.range.last + 1
    }
    if (cursor < raw.length) {
        out += Triple(false, "", raw.substring(cursor).trim())
    }
    if (out.isEmpty()) out += Triple(false, "", raw)
    return out
}
