package com.offline.flexer

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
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
        val addPhotos = rememberLauncherForActivityResult(
            ActivityResultContracts.OpenMultipleDocuments()
        ) { uris ->
            uris.forEach { uri ->
                runCatching { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
                val name = queryName(uri)
                if (files.none { it.uri == uri }) files.add(PickedFile(uri, name, contentResolver.getType(uri) ?: "image/*"))
            }
            message = if (uris.isEmpty()) "No photos added." else "${uris.size} photo(s) added."
        }
        val saveFile = rememberLauncherForActivityResult(
            ActivityResultContracts.CreateDocument("*/*")
        ) { uri ->
            if (uri != null) {
                val serviceIntent = Intent(this@MainActivity, FlexerMergeService::class.java).apply {
                    putStringArrayListExtra(FlexerMergeService.EXTRA_URIS, ArrayList(files.map { it.uri.toString() }))
                    putStringArrayListExtra(FlexerMergeService.EXTRA_NAMES, ArrayList(files.map { it.name }))
                    putStringArrayListExtra(FlexerMergeService.EXTRA_MIMES, ArrayList(files.map { it.mime }))
                    putExtra(FlexerMergeService.EXTRA_OUTPUT_KIND, kind.name)
                    putExtra(FlexerMergeService.EXTRA_DESTINATION, uri.toString())
                    clipData = android.content.ClipData.newUri(contentResolver, "Flexer output", uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
                }
                if (android.os.Build.VERSION.SDK_INT >= 26) startForegroundService(serviceIntent) else startService(serviceIntent)
                message = "Merge running in the background. Check the notification for its result."
                busy = false
            }
        }

        val requestNotificationPermission = rememberLauncherForActivityResult(
            ActivityResultContracts.RequestPermission()
        ) { granted ->
            if (granted) {
                saveFile.launch("Flexer_merged.${kind.extension}")
            } else {
                message = "Notification permission was denied. Enable Flexer notifications in Android Settings before starting a background merge."
            }
        }

        val flexerColors = darkColorScheme(
            primary = androidx.compose.ui.graphics.Color(0xFF8AB4F8),
            secondary = androidx.compose.ui.graphics.Color(0xFF80CBC4),
            background = androidx.compose.ui.graphics.Color(0xFF101318),
            surface = androidx.compose.ui.graphics.Color(0xFF191E26),
            onBackground = androidx.compose.ui.graphics.Color(0xFFE6EAF0),
            onSurface = androidx.compose.ui.graphics.Color(0xFFE6EAF0)
        )
        MaterialTheme(colorScheme = flexerColors) {
            Surface(Modifier.fillMaxSize(), color = flexerColors.background) {
                Column(Modifier.fillMaxSize().padding(20.dp)) {
                    Text("Flexer", style = MaterialTheme.typography.headlineLarge)
                    Text("Combine files locally on your device.", style = MaterialTheme.typography.bodyMedium)
                    Spacer(Modifier.height(18.dp))
                    Button(onClick = { addFiles.launch(arrayOf("*/*")) }, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                        Text("Add Files")
                    }
                    Spacer(Modifier.height(8.dp))
                    OutlinedButton(onClick = { addPhotos.launch(arrayOf("image/*")) }, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                        Text("Add Photos")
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
                        onClick = {
                            if (android.os.Build.VERSION.SDK_INT >= 33 &&
                                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                            ) {
                                requestNotificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
                            } else {
                                saveFile.launch("Flexer_merged.${kind.extension}")
                            }
                        },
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

    private fun uniqueName(name: String, index: Int): String {
        val cleaned = name.replace(Regex("[\\\\:*?\"<>|]"), "_").ifBlank { "file_${index + 1}" }
        return cleaned
    }
}
