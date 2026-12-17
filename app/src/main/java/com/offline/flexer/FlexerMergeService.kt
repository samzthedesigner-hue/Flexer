package com.offline.flexer

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.pdf.PdfDocument
import android.os.ParcelFileDescriptor
import android.text.TextPaint
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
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
                    var actualBytes = 0L
                    check.getInputStream(entry).use { input ->
                        val buffer = ByteArray(8192)
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            actualBytes += read
                        }
                    }
                    require(actualBytes == entry.size && actualBytes > 0L) {
                        "ZIP verification failed: '${entry.name}' has missing or corrupt content."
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

    /**
     * Text-first document compilation: extract native text from TXT/PDF, use
     * bundled on-device ML Kit OCR for images and scanned/image-only PDF pages,
     * then typeset all extracted text into one searchable PDF.
     */
    private fun mergePdf(files: List<ServicePickedFile>, destination: Uri) {
        val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        val sections = mutableListOf<String>()
        try {
            files.forEachIndexed { index, file ->
                val text = extractReadableText(file, recognizer).trim()
                require(text.isNotBlank()) {
                    "No readable text could be extracted from '${file.name}'. The PDF was not created."
                }
                sections += "SOURCE ${index + 1}: ${file.name}\n\n$text"
            }
            val completeText = sections.joinToString("\n\n" + "—".repeat(48) + "\n\n")
            val tempPdf = java.io.File.createTempFile("flexer_text_", ".pdf", cacheDir)
            try {
                writeTextPdf(completeText, tempPdf)
                val check = com.tom_roush.pdfbox.pdmodel.PDDocument.load(tempPdf)
                try {
                    require(check.numberOfPages > 0) { "PDF verification failed: no pages were generated." }
                    val extracted = com.tom_roush.pdfbox.text.PDFTextStripper().getText(check)
                    require(extracted.isNotBlank()) { "PDF verification failed: generated pages contain no selectable text." }
                } finally {
                    check.close()
                }
                contentResolver.openOutputStream(destination, "wt")?.use { output ->
                    tempPdf.inputStream().buffered().use { it.copyTo(output) }
                } ?: error("Cannot write the generated PDF to the selected destination.")
            } finally {
                tempPdf.delete()
            }
        } finally {
            recognizer.close()
        }
    }

    private fun extractReadableText(
        file: ServicePickedFile,
        recognizer: com.google.mlkit.vision.text.TextRecognizer
    ): String {
        val lower = file.name.lowercase()
        return when {
            lower.endsWith(".txt") || file.mime.startsWith("text/") -> {
                contentResolver.openInputStream(file.uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                    ?: error("Cannot open text file '${file.name}'.")
            }
            lower.endsWith(".pdf") || file.mime == "application/pdf" -> {
                val pdfFile = copyUriToTemp(file, ".pdf")
                try {
                    val nativeText = runCatching {
                        com.tom_roush.pdfbox.pdmodel.PDDocument.load(pdfFile).use { document ->
                            com.tom_roush.pdfbox.text.PDFTextStripper().getText(document)
                        }
                    }.getOrDefault("").trim()
                    if (nativeText.length >= 20) nativeText else ocrPdfPages(pdfFile, recognizer)
                } finally {
                    pdfFile.delete()
                }
            }
            file.mime.startsWith("image/") || lower.matches(Regex(".*\\.(png|jpe?g|webp|bmp)$")) -> {
                val bitmap = contentResolver.openInputStream(file.uri)?.use {
                    android.graphics.BitmapFactory.decodeStream(it)
                } ?: error("Cannot decode image '${file.name}'.")
                try { recognizeBitmap(bitmap, recognizer) } finally { bitmap.recycle() }
            }
            else -> error("PDF text compilation currently supports TXT, text-based/scanned PDF and images. Unsupported attachment: '${file.name}'.")
        }
    }

    private fun copyUriToTemp(file: ServicePickedFile, suffix: String): java.io.File {
        val temp = java.io.File.createTempFile("flexer_source_", suffix, cacheDir)
        try {
            val copied = contentResolver.openInputStream(file.uri)?.use { input ->
                temp.outputStream().use { output -> input.copyTo(output) }
            } ?: error("Cannot open '${file.name}'.")
            require(copied > 0L) { "Selected file '${file.name}' is empty." }
            return temp
        } catch (e: Exception) {
            temp.delete()
            throw e
        }
    }

    private fun ocrPdfPages(
        pdfFile: java.io.File,
        recognizer: com.google.mlkit.vision.text.TextRecognizer
    ): String {
        val result = StringBuilder()
        val descriptor = ParcelFileDescriptor.open(pdfFile, ParcelFileDescriptor.MODE_READ_ONLY)
        try {
            android.graphics.pdf.PdfRenderer(descriptor).use { renderer ->
                for (pageIndex in 0 until renderer.pageCount) {
                    renderer.openPage(pageIndex).use { page ->
                        val scale = minOf(2f, 2400f / maxOf(page.width, page.height).toFloat())
                        val bitmap = Bitmap.createBitmap(
                            (page.width * scale).toInt().coerceAtLeast(1),
                            (page.height * scale).toInt().coerceAtLeast(1),
                            Bitmap.Config.ARGB_8888
                        )
                        try {
                            page.render(bitmap, null, null, android.graphics.pdf.PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                            val text = recognizeBitmap(bitmap, recognizer).trim()
                            if (text.isNotBlank()) result.append("\n[Page ${pageIndex + 1}]\n").append(text)
                        } finally { bitmap.recycle() }
                    }
                }
            }
        } finally { descriptor.close() }
        return result.toString()
    }

    private fun recognizeBitmap(
        bitmap: Bitmap,
        recognizer: com.google.mlkit.vision.text.TextRecognizer
    ): String {
        val image = InputImage.fromBitmap(bitmap, 0)
        return Tasks.await(recognizer.process(image)).text
    }

    /** Write extracted text as selectable/searchable PDF text, with page wrapping. */
    private fun writeTextPdf(text: String, output: java.io.File) {
        val pdf = PdfDocument()
        val pageWidth = 595
        val pageHeight = 842
        val margin = 42f
        val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            textSize = 12f
        }
        val lineHeight = 18f
        var pageNumber = 0
        var page: PdfDocument.Page? = null
        var canvas: Canvas? = null
        var y = margin

        fun beginPage() {
            pageNumber++
            val info = PdfDocument.PageInfo.Builder(pageWidth, pageHeight, pageNumber).create()
            page = pdf.startPage(info)
            canvas = page!!.canvas
            canvas!!.drawColor(Color.WHITE)
            y = margin
        }
        fun endPage() {
            page?.let { pdf.finishPage(it) }
            page = null
            canvas = null
        }
        try {
            beginPage()
            text.split('\n').forEach { rawLine ->
                var remaining = rawLine.replace('\t', ' ')
                if (remaining.isEmpty()) remaining = " "
                while (remaining.isNotEmpty()) {
                    if (y + lineHeight > pageHeight - margin) {
                        endPage()
                        beginPage()
                    }
                    val count = paint.breakText(remaining, true, pageWidth - 2 * margin, null)
                    val safeCount = count.coerceAtLeast(1)
                    var line = remaining.substring(0, safeCount)
                    if (safeCount < remaining.length) {
                        val split = line.lastIndexOf(' ')
                        if (split > 0) line = line.substring(0, split)
                    }
                    canvas!!.drawText(line, margin, y + paint.textSize, paint)
                    y += lineHeight
                    remaining = remaining.substring(line.length).trimStart()
                }
            }
            endPage()
            output.outputStream().buffered().use { pdf.writeTo(it) }
        } finally {
            page?.let { pdf.finishPage(it) }
            pdf.close()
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
