package com.offline.flexer

import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

private data class PickedFile(val uri: Uri, val name: String, val mime: String)

private enum class OutputKind(val label: String, val extension: String) {
    PDF("PDF document", "pdf"),
    TEXT("Text file", "txt"),
    CSV("CSV file", "csv"),
    ZIP("ZIP archive", "zip"),
    BINARY("Binary file", "bin")
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        PDFBoxResourceLoader.init(applicationContext)
        setContent { FlexerScreen() }
    }

    @Composable
    private fun FlexerScreen() {
        val files = remember { mutableStateListOf<PickedFile>() }
        var kind by remember { mutableStateOf(OutputKind.ZIP) }
        var expanded by remember { mutableStateOf(false) }
        var busy by remember { mutableStateOf(false) }
        var message by remember { mutableStateOf("Add files to begin.") }
        var pendingOutput by remember { mutableStateOf<Uri?>(null) }

        val addFiles = rememberLauncherForActivityResult(
            ActivityResultContracts.OpenMultipleDocuments()
        ) { uris ->
            uris.forEach { uri ->
                runCatching { contentResolver.takePersistableUriPermission(uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION) }
                val name = queryName(uri)
                if (files.none { it.uri == uri }) files.add(PickedFile(uri, name, contentResolver.getType(uri) ?: "application/octet-stream"))
            }
            message = if (uris.isEmpty()) "No files added." else "${uris.size} file(s) added."
        }
        val saveFile = rememberLauncherForActivityResult(
            ActivityResultContracts.CreateDocument("*/*")
        ) { uri ->
            if (uri != null) {
                pendingOutput = uri
                busy = true
                lifecycleScope.launch {
                    message = try {
                        withContext(Dispatchers.IO) { mergeFiles(files.toList(), kind, uri) }
                        "Merge completed successfully."
                    } catch (e: Exception) {
                        "Could not merge files: ${e.message ?: "unsupported or invalid input"}"
                    } finally { busy = false }
                }
            }
        }

        MaterialTheme {
            Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                Column(Modifier.fillMaxSize().padding(20.dp)) {
                    Text("Flexer", style = MaterialTheme.typography.headlineLarge)
                    Text("Combine files locally on your device.", style = MaterialTheme.typography.bodyMedium)
                    Spacer(Modifier.height(18.dp))
                    Button(onClick = { addFiles.launch(arrayOf("*/*")) }, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                        Text("Add Files")
                    }
                    Spacer(Modifier.height(10.dp))
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                        Text("${files.size} selected", modifier = Modifier.weight(1f))
                        TextButton(onClick = { files.clear(); message = "Selection cleared." }, enabled = files.isNotEmpty() && !busy) { Text("Clear all") }
                    }
                    if (files.isEmpty()) {
                        Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                            Text("Your selected files will appear here.")
                        }
                    } else {
                        LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            itemsIndexed(files, key = { _, item -> item.uri.toString() }) { index, item ->
                                ElevatedCard(Modifier.fillMaxWidth()) {
                                    Row(Modifier.padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
                                        Column(Modifier.weight(1f)) {
                                            Text(item.name, style = MaterialTheme.typography.bodyMedium)
                                            Text(item.mime, style = MaterialTheme.typography.labelSmall)
                                        }
                                        TextButton(enabled = index > 0 && !busy, onClick = {
                                            val previous = files[index - 1]; files[index - 1] = files[index]; files[index] = previous
                                        }) { Text("↑") }
                                        TextButton(enabled = index < files.lastIndex && !busy, onClick = {
                                            val next = files[index + 1]; files[index + 1] = files[index]; files[index] = next
                                        }) { Text("↓") }
                                        TextButton(enabled = !busy, onClick = { files.removeAt(index) }) { Text("Remove") }
                                    }
                                }
                            }
                        }
                    }
                    Spacer(Modifier.height(12.dp))
                    Text("Output format", style = MaterialTheme.typography.titleMedium)
                    Box {
                        OutlinedButton(onClick = { expanded = true }, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                            Text(kind.label)
                        }
                        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                            OutputKind.entries.forEach { option ->
                                DropdownMenuItem(text = { Text(option.label) }, onClick = { kind = option; expanded = false })
                            }
                        }
                    }
                    Spacer(Modifier.height(12.dp))
                    Button(
                        onClick = { saveFile.launch("Flexer_merged.${kind.extension}") },
                        enabled = files.size >= 2 && !busy,
                        modifier = Modifier.fillMaxWidth()
                    ) { Text(if (busy) "Merging…" else "Merge and Save") }
                    Spacer(Modifier.height(8.dp))
                    Text(message, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }

    private fun queryName(uri: Uri): String {
        val cursor = contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)
        cursor?.use { if (it.moveToFirst()) return it.getString(0) ?: "file" }
        return uri.lastPathSegment?.substringAfterLast('/') ?: "file"
    }

    private fun mergeFiles(items: List<PickedFile>, output: OutputKind, destination: Uri) {
        when (output) {
            OutputKind.ZIP -> contentResolver.openOutputStream(destination)!!.use { raw ->
                ZipOutputStream(raw).use { zip ->
                    items.forEachIndexed { index, item ->
                        val safeName = item.name.substringAfterLast('/').ifBlank { "file_${index + 1}" }
                        zip.putNextEntry(ZipEntry(uniqueName(safeName, index)))
                        contentResolver.openInputStream(item.uri)!!.use { it.copyTo(zip) }
                        zip.closeEntry()
                    }
                }
            }
            OutputKind.BINARY -> contentResolver.openOutputStream(destination)!!.use { out ->
                items.forEach { item -> contentResolver.openInputStream(item.uri)!!.use { it.copyTo(out) } }
            }
            OutputKind.TEXT, OutputKind.CSV -> {
                contentResolver.openOutputStream(destination)!!.bufferedWriter(Charsets.UTF_8).use { writer ->
                    items.forEachIndexed { index, item ->
                        val name = item.name.lowercase()
                        val valid = if (output == OutputKind.CSV) name.endsWith(".csv") else name.endsWith(".txt") || item.mime.startsWith("text/")
                        require(valid) { "${item.name} is not a compatible ${output.extension.uppercase()} file" }
                        if (index > 0 && output == OutputKind.TEXT) writer.appendLine()
                        contentResolver.openInputStream(item.uri)!!.bufferedReader(Charsets.UTF_8).use { reader -> reader.copyTo(writer) }
                        if (output == OutputKind.CSV && index < items.lastIndex) writer.appendLine()
                    }
                }
            }
            OutputKind.PDF -> mergePdf(items, destination)
        }
    }

    private fun mergePdf(items: List<PickedFile>, destination: Uri) {
        val merger = org.apache.pdfbox.multipdf.PDFMergerUtility()
        val tempFiles = mutableListOf<java.io.File>()
        try {
            items.forEach { item ->
                val temp = java.io.File.createTempFile("flexer_", ".pdf", cacheDir)
                tempFiles.add(temp)
                val lower = item.name.lowercase()
                when {
                    lower.endsWith(".pdf") || item.mime == "application/pdf" ->
                        contentResolver.openInputStream(item.uri)!!.use { input -> temp.outputStream().use { input.copyTo(it) } }
                    item.mime.startsWith("image/") || lower.matches(Regex(".*\\.(png|jpe?g|webp|bmp)$")) -> {
                        val bitmap = contentResolver.openInputStream(item.uri)!!.use { android.graphics.BitmapFactory.decodeStream(it) }
                            ?: error("Could not read image ${item.name}")
                        val document = org.apache.pdfbox.pdmodel.PDDocument()
                        try {
                            val page = org.apache.pdfbox.pdmodel.PDPage(org.apache.pdfbox.pdmodel.common.PDRectangle(bitmap.width.toFloat().coerceAtLeast(1f), bitmap.height.toFloat().coerceAtLeast(1f)))
                            document.addPage(page)
                            val image = org.apache.pdfbox.pdmodel.graphics.image.LosslessFactory.createFromImage(document, bitmap)
                            org.apache.pdfbox.pdmodel.PDPageContentStream(document, page).use { stream ->
                                stream.drawImage(image, 0f, 0f, page.mediaBox.width, page.mediaBox.height)
                            }
                            document.save(temp)
                        } finally { document.close(); bitmap.recycle() }
                    }
                    else -> error("PDF output supports PDF and image files. Unsupported: ${item.name}")
                }
                merger.addSource(temp)
            }
            merger.destinationFileName = "unused.pdf"
            contentResolver.openOutputStream(destination)!!.use { output ->
                merger.mergeDocuments(org.apache.pdfbox.io.MemoryUsageSetting.setupMainMemoryOnly())
                val merged = java.io.File(cacheDir, "flexer_merged_${System.nanoTime()}.pdf")
                // Merge to a temporary destination, then copy to the selected document.
                merger.destinationFileName = merged.absolutePath
                merger.mergeDocuments(org.apache.pdfbox.io.MemoryUsageSetting.setupMainMemoryOnly())
                merged.inputStream().use { it.copyTo(output) }
                merged.delete()
            }
        } finally { tempFiles.forEach { it.delete() } }
    }

    private fun uniqueName(name: String, index: Int): String {
        val cleaned = name.replace(Regex("[\\\\:*?\"<>|]"), "_").ifBlank { "file_${index + 1}" }
        return cleaned
    }
}
