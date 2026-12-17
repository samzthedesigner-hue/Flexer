package com.offline.flexer

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

private data class ServicePickedFile(val uri: Uri, val name: String, val mime: String)
private enum class ServiceOutputKind { PDF, TEXT, CSV, ZIP, BINARY }

class FlexerMergeService : Service() {
    companion object {
        const val EXTRA_URIS = "flexer.uris"
        const val EXTRA_NAMES = "flexer.names"
        const val EXTRA_MIMES = "flexer.mimes"
        const val EXTRA_OUTPUT_KIND = "flexer.output_kind"
        const val EXTRA_DESTINATION = "flexer.destination"
        private const val CHANNEL_ID = "flexer_file_jobs"
        private const val NOTIFICATION_ID = 4201
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()
        PDFBoxResourceLoader.init(applicationContext)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(CHANNEL_ID, "File processing", NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(NOTIFICATION_ID, buildNotification("Preparing your merge…", true))
        val uris = intent?.getStringArrayListExtra(EXTRA_URIS).orEmpty()
        val names = intent?.getStringArrayListExtra(EXTRA_NAMES).orEmpty()
        val mimes = intent?.getStringArrayListExtra(EXTRA_MIMES).orEmpty()
        val kind = runCatching { ServiceOutputKind.valueOf(intent?.getStringExtra(EXTRA_OUTPUT_KIND) ?: "") }.getOrNull()
        val destination = intent?.getStringExtra(EXTRA_DESTINATION)?.let { Uri.parse(it) }
        if (uris.size < 2 || names.size != uris.size || mimes.size != uris.size || kind == null || destination == null) {
            finish("Merge could not start: invalid job details.")
            stopSelf(startId)
            return START_NOT_STICKY
        }
        val files = uris.indices.map { ServicePickedFile(Uri.parse(uris[it]), names[it], mimes[it]) }
        scope.launch {
            try {
                mergeFiles(files, kind, destination)
                finish("Merge completed successfully.")
            } catch (e: Exception) {
                finish("Merge failed: " + (e.message ?: "unsupported or invalid input"))
            } finally {
                stopSelf(startId)
            }
        }
        return START_NOT_STICKY
    }

    private fun buildNotification(message: String, ongoing: Boolean): Notification =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle("Flexer")
            .setContentText(message)
            .setOngoing(ongoing)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()

    private fun finish(message: String) {
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, buildNotification(message, false))
    }

    private fun mergeFiles(files: List<ServicePickedFile>, kind: ServiceOutputKind, destination: Uri) {
        when (kind) {
            ServiceOutputKind.ZIP -> createVerifiedZip(files, destination)
            ServiceOutputKind.BINARY -> contentResolver.openOutputStream(destination)!!.use { out ->
                files.forEach { file -> contentResolver.openInputStream(file.uri)!!.use { it.copyTo(out) } }
            }
            ServiceOutputKind.TEXT, ServiceOutputKind.CSV -> contentResolver.openOutputStream(destination)!!.bufferedWriter(Charsets.UTF_8).use { writer ->
                files.forEachIndexed { index, file ->
                    val lower = file.name.lowercase()
                    val valid = if (kind == ServiceOutputKind.CSV) lower.endsWith(".csv") else lower.endsWith(".txt") || file.mime.startsWith("text/")
                    require(valid) { "${file.name} is not a compatible ${kind.name} file" }
                    if (index > 0) writer.appendLine()
                    contentResolver.openInputStream(file.uri)!!.bufferedReader(Charsets.UTF_8).use { it.copyTo(writer) }
                }
            }
            ServiceOutputKind.PDF -> mergePdf(files, destination)
        }
    }


    /**
     * Stage and verify every selected input before touching the destination.
     * Some document providers can return an empty stream for a stale/unreadable
     * URI; never publish a ZIP containing silent zero-byte entries.
     */
    private fun createVerifiedZip(files: List<ServicePickedFile>, destination: Uri) {
        val staged = mutableListOf<Pair<ServicePickedFile, java.io.File>>()
        val zipFile = java.io.File.createTempFile("flexer_output_", ".zip", cacheDir)
        try {
            files.forEachIndexed { index, file ->
                val source = contentResolver.openInputStream(file.uri)
                    ?: error("Cannot open selected file: ${file.name}. Please select it again.")
                val temp = java.io.File.createTempFile("flexer_input_${index}_", ".tmp", cacheDir)
                staged.add(file to temp)
                val copied = source.use { input -> temp.outputStream().use { output -> input.copyTo(output) } }
                require(copied > 0L && temp.length() > 0L) {
                    "The selected file '${file.name}' returned 0 bytes. It was not added. Re-select the original file and try again."
                }
            }

            ZipOutputStream(zipFile.outputStream().buffered()).use { zip ->
                val used = mutableSetOf<String>()
                staged.forEachIndexed { index, pair ->
                    val (file, temp) = pair
                    val base = cleanName(file.name, index)
                    var entry = base
                    val dot = base.lastIndexOf('.').takeIf { it > 0 } ?: base.length
                    val stem = base.substring(0, dot)
                    val ext = base.substring(dot)
                    var n = 2
                    while (!used.add(entry)) { entry = "${stem}_${n++}${ext}" }
                    zip.putNextEntry(ZipEntry(entry))
                    temp.inputStream().buffered().use { it.copyTo(zip) }
                    zip.closeEntry()
                }
            }

            java.util.zip.ZipFile(zipFile).use { check ->
                val entries = check.entries()
                var count = 0
                while (entries.hasMoreElements()) {
                    val entry = entries.nextElement()
                    require(!entry.isDirectory && entry.size > 0L) {
                        "ZIP verification failed: '${entry.name}' is empty."
                    }
                    count++
                }
                require(count == files.size) {
                    "ZIP verification failed: expected ${files.size} files but found $count."
                }
            }

            contentResolver.openOutputStream(destination, "wt")?.use { output ->
                zipFile.inputStream().buffered().use { it.copyTo(output) }
            } ?: error("Cannot write to the selected destination.")
        } finally {
            staged.forEach { it.second.delete() }
            zipFile.delete()
        }
    }

    private fun mergePdf(files: List<ServicePickedFile>, destination: Uri) {
        val merger = com.tom_roush.pdfbox.multipdf.PDFMergerUtility()
        val temps = mutableListOf<java.io.File>()
        try {
            files.forEach { file ->
                val temp = java.io.File.createTempFile("flexer_", ".pdf", cacheDir)
                temps.add(temp)
                val lower = file.name.lowercase()
                when {
                    lower.endsWith(".pdf") || file.mime == "application/pdf" ->
                        contentResolver.openInputStream(file.uri)!!.use { input -> temp.outputStream().use { input.copyTo(it) } }
                    file.mime.startsWith("image/") || lower.matches(Regex(".*\\.(png|jpe?g|webp|bmp)$")) -> {
                        val bitmap = contentResolver.openInputStream(file.uri)!!.use { android.graphics.BitmapFactory.decodeStream(it) }
                            ?: error("Could not read image " + file.name)
                        val document = com.tom_roush.pdfbox.pdmodel.PDDocument()
                        try {
                            val page = com.tom_roush.pdfbox.pdmodel.PDPage(
                                com.tom_roush.pdfbox.pdmodel.common.PDRectangle(
                                    bitmap.width.toFloat().coerceAtLeast(1f),
                                    bitmap.height.toFloat().coerceAtLeast(1f)
                                )
                            )
                            document.addPage(page)
                            val image = com.tom_roush.pdfbox.pdmodel.graphics.image.LosslessFactory.createFromImage(document, bitmap)
                            com.tom_roush.pdfbox.pdmodel.PDPageContentStream(document, page).use { stream ->
                                stream.drawImage(image, 0f, 0f, page.mediaBox.width, page.mediaBox.height)
                            }
                            document.save(temp)
                        } finally {
                            document.close()
                            bitmap.recycle()
                        }
                    }
                    else -> error("PDF output accepts PDF files and photos only: " + file.name)
                }
                merger.addSource(temp)
            }
            val merged = java.io.File.createTempFile("flexer_merged_", ".pdf", cacheDir)
            try {
                merger.destinationFileName = merged.absolutePath
                merger.mergeDocuments(com.tom_roush.pdfbox.io.MemoryUsageSetting.setupMainMemoryOnly())
                contentResolver.openOutputStream(destination)!!.use { output ->
                    merged.inputStream().use { it.copyTo(output) }
                }
            } finally {
                merged.delete()
            }
        } finally {
            temps.forEach { it.delete() }
        }
    }

    private fun cleanName(name: String, index: Int): String =
        name.substringAfterLast('/').replace(Regex("[\\\\:*?\"<>|]"), "_").ifBlank { "file_${index + 1}" }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}
