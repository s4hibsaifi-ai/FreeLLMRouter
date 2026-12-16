package com.freellmrouter.app.ui.screens

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Base64
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.freellmrouter.app.data.db.StoredChatMessage
import com.freellmrouter.app.domain.model.Modality
import com.freellmrouter.app.ui.AppViewModel
import com.freellmrouter.app.ui.UiState
import com.freellmrouter.app.ui.components.FormattedChatContent
import java.io.ByteArrayOutputStream

@Composable
fun PlaygroundScreen(ui: UiState, vm: AppViewModel) {
    val context = LocalContext.current
    var prompt by remember { mutableStateOf("") }
    var attachedImageDataUrl by remember { mutableStateOf<String?>(null) }
    var attachedTextLabel by remember { mutableStateOf<String?>(null) }
    var attachedTextBody by remember { mutableStateOf<String?>(null) }
    var editingMessage by remember { mutableStateOf<StoredChatMessage?>(null) }
    var editBuffer by remember { mutableStateOf("") }
    var showModelPicker by remember { mutableStateOf(false) }
    var modelSearch by remember { mutableStateOf("") }

    val imagePicker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
        if (uri != null) {
            runCatching {
                context.contentResolver.openInputStream(uri)?.use { stream ->
                    val bmp = BitmapFactory.decodeStream(stream) ?: return@use
                    val scaled = if (bmp.width > 1024 || bmp.height > 1024) {
                        val scale = 1024f / maxOf(bmp.width, bmp.height)
                        Bitmap.createScaledBitmap(bmp, (bmp.width * scale).toInt(), (bmp.height * scale).toInt(), true)
                    } else bmp
                    val out = ByteArrayOutputStream()
                    scaled.compress(Bitmap.CompressFormat.JPEG, 82, out)
                    val b64 = Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
                    attachedImageDataUrl = "data:image/jpeg;base64,$b64"
                }
            }
        }
    }

    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
        if (uri != null) {
            runCatching {
                context.contentResolver.openInputStream(uri)?.bufferedReader()?.use { reader ->
                    attachedTextBody = reader.readText().take(32_000)
                    attachedTextLabel = uri.lastPathSegment?.substringAfterLast('.', "txt") ?: "txt"
                }
            }
        }
    }

    val modelChoices = remember(ui.models) {
        listOf("auto", "auto:smart", "auto:fast", "fusion") +
            ui.models.filter { it.enabled && it.modality == Modality.CHAT }.map { it.id }
    }

    Column(modifier = Modifier.fillMaxSize().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        // Conversation & Export Bar
        Row(
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            OutlinedButton(onClick = { vm.newConversation() }) { Text("+ New") }
            ui.conversations.take(8).forEach { convo ->
                FilterChip(
                    selected = convo.id == ui.activeConversationId,
                    onClick = { vm.selectConversation(convo.id) },
                    label = { Text(convo.title.take(18)) }
                )
            }
            if (ui.chatMessages.isNotEmpty()) {
                OutlinedButton(onClick = {
                    val md = vm.exportActiveChatMarkdown()
                    val share = Intent(Intent.ACTION_SEND).apply {
                        type = "text/markdown"
                        putExtra(Intent.EXTRA_TEXT, md)
                    }
                    context.startActivity(Intent.createChooser(share, "Export Markdown"))
                }) { Text("Export MD") }
                OutlinedButton(onClick = {
                    val js = vm.exportActiveChatJson()
                    val share = Intent(Intent.ACTION_SEND).apply {
                        type = "application/json"
                        putExtra(Intent.EXTRA_TEXT, js)
                    }
                    context.startActivity(Intent.createChooser(share, "Export JSON"))
                }) { Text("Export JSON") }
            }
        }

        // Model selector
        Row(
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            OutlinedButton(onClick = { showModelPicker = true }) {
                Text("Model: ${ui.selectedChatModel} ▾")
            }
            listOf("auto", "auto:smart", "auto:fast", "fusion").forEach { id ->
                FilterChip(
                    selected = ui.selectedChatModel == id,
                    onClick = { vm.selectChatModel(id) },
                    label = { Text(id) }
                )
            }
        }

        // Messages list
        LazyColumn(
            modifier = Modifier.weight(1f).fillMaxWidth(),
            contentPadding = PaddingValues(vertical = 4.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            items(ui.chatMessages, key = { it.id }) { msg ->
                val isUser = msg.role == "user"
                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = if (isUser) MaterialTheme.colorScheme.primaryContainer
                        else MaterialTheme.colorScheme.surfaceVariant
                    ),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text(
                                text = if (isUser) "You" else "Assistant",
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.SemiBold
                            )
                            msg.routedVia?.let { via ->
                                Text(
                                    text = "$via · ${msg.latencyMs ?: 0}ms",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.primary
                                )
                            }
                        }
                        if (!msg.imageBase64.isNullOrBlank()) {
                            Text("[Image attached]", style = MaterialTheme.typography.labelSmall)
                        }
                        FormattedChatContent(msg.content)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (isUser) {
                                TextButton(onClick = {
                                    editingMessage = msg
                                    editBuffer = msg.content
                                }) { Text("Edit") }
                            } else if (msg.id == ui.chatMessages.lastOrNull()?.id && !ui.isStreaming) {
                                TextButton(onClick = { vm.regenerateLast() }) { Text("Regenerate") }
                            }
                        }
                    }
                }
            }

            if (ui.isStreaming) {
                item {
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(modifier = Modifier.padding(12.dp)) {
                            Text("Streaming…", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                            FormattedChatContent(ui.streamingBuffer.ifBlank { "..." })
                        }
                    }
                }
            }
        }

        // Attachment pills
        if (attachedImageDataUrl != null || attachedTextBody != null) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (attachedImageDataUrl != null) {
                    FilterChip(selected = true, onClick = { attachedImageDataUrl = null }, label = { Text("Image x") })
                }
                if (attachedTextBody != null) {
                    FilterChip(selected = true, onClick = { attachedTextBody = null }, label = { Text("File.${attachedTextLabel} x") })
                }
            }
        }

        // Composer
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            OutlinedButton(onClick = { imagePicker.launch("image/*") }) { Text("Img") }
            OutlinedButton(onClick = { filePicker.launch("text/*") }) { Text("File") }
            OutlinedTextField(
                value = prompt,
                onValueChange = { prompt = it },
                placeholder = { Text("Message ${ui.selectedChatModel}…") },
                maxLines = 4,
                modifier = Modifier.weight(1f)
            )
            if (ui.isStreaming) {
                Button(onClick = { vm.stopStreaming() }) { Text("Stop") }
            } else {
                Button(onClick = {
                    val p = prompt
                    val img = attachedImageDataUrl
                    val lbl = attachedTextLabel
                    val body = attachedTextBody
                    prompt = ""
                    attachedImageDataUrl = null
                    attachedTextLabel = null
                    attachedTextBody = null
                    vm.sendChatMessage(p, img, lbl, body)
                }) { Text("Send") }
            }
        }
    }

    editingMessage?.let { target ->
        AlertDialog(
            onDismissRequest = { editingMessage = null },
            title = { Text("Edit Message & Resend") },
            text = {
                OutlinedTextField(value = editBuffer, onValueChange = { editBuffer = it }, minLines = 3)
            },
            confirmButton = {
                Button(onClick = {
                    vm.editAndResend(target, editBuffer)
                    editingMessage = null
                }) { Text("Resend") }
            },
            dismissButton = { TextButton(onClick = { editingMessage = null }) { Text("Cancel") } }
        )
    }

    if (showModelPicker) {
        val matching = remember(modelChoices, modelSearch) {
            if (modelSearch.isBlank()) modelChoices
            else modelChoices.filter { it.contains(modelSearch, ignoreCase = true) }
        }
        AlertDialog(
            onDismissRequest = { showModelPicker = false },
            title = { Text("Select Model (${modelChoices.size})") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = modelSearch,
                        onValueChange = { modelSearch = it },
                        label = { Text("Filter models…") },
                        singleLine = true
                    )
                    LazyColumn(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        items(matching) { id ->
                            TextButton(onClick = {
                                vm.selectChatModel(id)
                                showModelPicker = false
                            }) { Text(id) }
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { showModelPicker = false }) { Text("Close") } }
        )
    }
}
