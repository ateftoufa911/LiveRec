package com.liverec.app.engine

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.FileProvider
import androidx.documentfile.provider.DocumentFile
import com.liverec.app.model.RecordingEntry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit

class LiveRecorder(private val context: Context) {

    @Volatile
    private var activeProcess: Process? = null

    @Volatile
    private var stopRequested: Boolean = false

    data class LiveMetrics(
        val timeText: String,
        val sizeBytes: Long,
        val bitrateText: String,
        val fpsText: String
    )

    suspend fun recordStream(
        stream: StreamResolver.ResolvedStream,
        maxHeight: Int,
        targetTreeUri: Uri?,
        onMetrics: (LiveMetrics) -> Unit
    ): RecordingEntry = withContext(Dispatchers.IO) {
        EngineManager.ensureInitialized(context)
        stopRequested = false

        val ffmpegBin = findFfmpegBinary(context)
            ?: throw IllegalStateException("Binaire FFmpeg introuvable dans l'application.")
        val libPaths = findLibraryDirectories(context).joinToString(":")

        val workRoot = File(context.getExternalFilesDir(null), "live_work")
        val jobDir = File(workRoot, UUID.randomUUID().toString()).apply { mkdirs() }

        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val safeTitle = stream.title
            .replace(Regex("""[^\w\-]+"""), "_")
            .trim('_')
            .take(40)
            .ifBlank { "Live" }
        val fileName = "LiveRec_${safeTitle}_$timestamp.mp4"
        val tempOutput = File(jobDir, fileName)

        try {
            val cmd = buildFfmpegCommand(
                ffmpegPath = ffmpegBin.absolutePath,
                stream = stream,
                maxHeight = maxHeight,
                outputPath = tempOutput.absolutePath
            )

            val pb = ProcessBuilder(cmd).redirectErrorStream(true)
            if (libPaths.isNotBlank()) {
                pb.environment()["LD_LIBRARY_PATH"] = libPaths
            }

            val proc = pb.start()
            activeProcess = proc

            var lastTime = "00:00:00"
            var lastBitrate = "-"
            var lastFps = "-"
            val tailLines = ArrayDeque<String>(12)

            InputStreamReader(proc.inputStream).use { reader ->
                val lineBuf = StringBuilder()
                while (true) {
                    val ch = reader.read()
                    if (ch == -1) break
                    if (ch == '\r'.code || ch == '\n'.code) {
                        if (lineBuf.isNotEmpty()) {
                            val line = lineBuf.toString()
                            lineBuf.clear()
                            if (tailLines.size >= 12) tailLines.removeFirst()
                            tailLines.addLast(line)

                            val parsed = parseFfmpegProgress(line, tempOutput)
                            if (parsed != null) {
                                lastTime = parsed.timeText
                                lastBitrate = parsed.bitrateText
                                lastFps = parsed.fpsText
                                onMetrics(parsed)
                            }
                        }
                    } else {
                        lineBuf.append(ch.toChar())
                    }
                }
            }

            val exitCode = proc.waitFor()
            activeProcess = null

            if (!tempOutput.exists() || tempOutput.length() < 1024L) {
                val errDetail = tailLines.takeLast(3).joinToString(" | ")
                throw IllegalStateException(
                    "Enregistrement vide (code $exitCode). ${errDetail.ifBlank { "Flux inaccessible." }}"
                )
            }

            val finalSize = tempOutput.length()
            val (destLabel, contentUri) = saveToDestination(
                context = context,
                sourceFile = tempOutput,
                fileName = fileName,
                targetTreeUri = targetTreeUri
            )

            RecordingEntry(
                id = UUID.randomUUID().toString(),
                fileName = fileName,
                durationText = lastTime,
                sizeBytes = finalSize,
                destinationLabel = destLabel,
                contentUri = contentUri
            )
        } finally {
            activeProcess = null
            jobDir.deleteRecursively()
        }
    }

    fun stopGracefully() {
        stopRequested = true
        val proc = activeProcess ?: return
        Thread {
            try {
                // Envoie 'q' sur stdin pour que FFmpeg écrive proprement la fin du MP4
                proc.outputStream.write("q\n".toByteArray())
                proc.outputStream.flush()
                val finished = proc.waitFor(5, TimeUnit.SECONDS)
                if (!finished) {
                    proc.destroy()
                }
            } catch (_: Exception) {
                runCatching { proc.destroy() }
            }
        }.start()
    }

    private fun buildFfmpegCommand(
        ffmpegPath: String,
        stream: StreamResolver.ResolvedStream,
        maxHeight: Int,
        outputPath: String
    ): List<String> {
        val cmd = mutableListOf(ffmpegPath, "-y", "-hide_banner", "-loglevel", "info")

        fun appendInputArgs(inputUrl: String) {
            val lower = inputUrl.lowercase()
            if (lower.startsWith("http://") || lower.startsWith("https://")) {
                cmd.addAll(
                    listOf(
                        "-reconnect", "1",
                        "-reconnect_streamed", "1",
                        "-reconnect_delay_max", "5"
                    )
                )
                if (stream.headers.isNotEmpty()) {
                    val hdrStr = stream.headers.entries.joinToString("\r\n") { (k, v) -> "$k: $v" }
                    cmd.add("-headers")
                    cmd.add("$hdrStr\r\n")
                }
            } else if (lower.startsWith("rtsp://")) {
                cmd.addAll(listOf("-rtsp_transport", "tcp"))
            }
            cmd.add("-i")
            cmd.add(inputUrl)
        }

        appendInputArgs(stream.videoUrl)
        if (!stream.audioUrl.isNullOrBlank()) {
            appendInputArgs(stream.audioUrl)
            cmd.addAll(listOf("-map", "0:v:0", "-map", "1:a:0"))
        }

        if (maxHeight > 0) {
            cmd.add("-vf")
            cmd.add("scale=-2:'min($maxHeight,ih)'")
        }

        // Encodage MP4 H.264 + AAC avec fragmentation résiliente aux coupures
        cmd.addAll(
            listOf(
                "-c:v", "libx264",
                "-preset", "veryfast",
                "-crf", "23",
                "-pix_fmt", "yuv420p",
                "-g", "60",
                "-c:a", "aac",
                "-b:a", "128k",
                "-movflags", "+frag_keyframe+empty_moov+default_base_moof",
                outputPath
            )
        )
        return cmd
    }

    private fun parseFfmpegProgress(line: String, outputFile: File): LiveMetrics? {
        if (!line.contains("time=")) return null
        val timeMatch = Regex("""time=(\d{2}:\d{2}:\d{2})""").find(line)?.groupValues?.get(1)
            ?: return null
        val bitrateMatch = Regex("""bitrate=\s*([^\s]+)""").find(line)?.groupValues?.get(1) ?: "-"
        val fpsMatch = Regex("""fps=\s*([^\s]+)""").find(line)?.groupValues?.get(1) ?: "-"
        val fileBytes = if (outputFile.exists()) outputFile.length() else 0L
        return LiveMetrics(
            timeText = timeMatch,
            sizeBytes = fileBytes,
            bitrateText = bitrateMatch,
            fpsText = fpsMatch
        )
    }

    private fun findFfmpegBinary(context: Context): File? {
        val searchRoots = listOfNotNull(
            File(context.applicationInfo.nativeLibraryDir),
            File(context.noBackupFilesDir, "youtubedl-android"),
            File(context.filesDir, "youtubedl-android")
        )
        for (root in searchRoots) {
            if (!root.exists()) continue
            val match = root.walkTopDown().firstOrNull { file ->
                file.isFile && (file.name == "libffmpeg.so" || file.name == "ffmpeg" || file.name == "libffmpeg.bin.so")
            }
            if (match != null && (match.canExecute() || match.setExecutable(true))) {
                return match
            }
        }
        return null
    }

    private fun findLibraryDirectories(context: Context): List<String> {
        val dirs = LinkedHashSet<String>()
        dirs.add(context.applicationInfo.nativeLibraryDir)
        val noBackup = File(context.noBackupFilesDir, "youtubedl-android")
        if (noBackup.exists()) {
            noBackup.walkTopDown()
                .filter { it.isDirectory && it.name == "lib" }
                .forEach { dirs.add(it.absolutePath) }
        }
        return dirs.toList()
    }

    private fun saveToDestination(
        context: Context,
        sourceFile: File,
        fileName: String,
        targetTreeUri: Uri?
    ): Pair<String, Uri> {
        if (targetTreeUri != null) {
            val tree = DocumentFile.fromTreeUri(context, targetTreeUri)
                ?: throw IllegalStateException("Dossier de destination inaccessible.")
            val targetDoc = tree.createFile("video/mp4", fileName)
                ?: throw IllegalStateException("Impossible de créer le fichier dans ce dossier.")
            context.contentResolver.openOutputStream(targetDoc.uri)?.use { out ->
                FileInputStream(sourceFile).use { input -> input.copyTo(out) }
            } ?: throw IllegalStateException("Flux de sortie inaccessible.")
            return (tree.name ?: "Dossier personnalisé") to targetDoc.uri
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                put(MediaStore.Downloads.MIME_TYPE, "video/mp4")
                put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/LiveRec")
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val resolver = context.contentResolver
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("Erreur MediaStore lors de l'enregistrement.")
            resolver.openOutputStream(uri)?.use { out ->
                FileInputStream(sourceFile).use { input -> input.copyTo(out) }
            } ?: throw IllegalStateException("Impossible d'écrire dans Téléchargements/LiveRec.")
            values.clear()
            values.put(MediaStore.Downloads.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            return "Téléchargements/LiveRec" to uri
        } else {
            @Suppress("DEPRECATION")
            val dir = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                "LiveRec"
            ).apply { mkdirs() }
            val target = File(dir, fileName)
            FileInputStream(sourceFile).use { input ->
                FileOutputStream(target).use { out -> input.copyTo(out) }
            }
            val uri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                target
            )
            return "Download/LiveRec" to uri
        }
    }
}
