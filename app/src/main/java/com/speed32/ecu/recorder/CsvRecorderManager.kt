package com.speed32.ecu.recorder

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.FileProvider
import com.speed32.ecu.model.BleConstants
import com.speed32.ecu.model.SavedCsvFile
import com.speed32.ecu.model.TelemetryFrame
import java.io.BufferedWriter
import java.io.File
import java.io.FileOutputStream
import java.io.FileWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class RecorderStats(
    val isRecording: Boolean = false,
    val rowCount: Int = 0,
    val droppedSeq: Long = 0L,
    val estimatedBytes: Long = BleConstants.CSV_HEADER.length.toLong() + 1L,
    val actualHz: Float = 0f,
    val durationSec: Long = 0L,
    val activeProfile: String = "ECU"
)

data class ExportResult(
    val ok: Boolean,
    val fileName: String = "",
    val publicLocation: String = "",
    val localCopy: File? = null,
    val error: String = ""
)

class CsvRecorderManager(private val appContext: Context) {

    companion object {
        private const val CACHE_FILE_NAME = "active_session_cache.csv"
        private const val EXPORTS_DIR_NAME = "exports"
        private const val FLUSH_EVERY_ROWS = 20
    }

    private val cacheFile: File get() = File(appContext.filesDir, CACHE_FILE_NAME)
    private val exportsDir: File get() = File(appContext.filesDir, EXPORTS_DIR_NAME).apply { mkdirs() }

    private var writer: BufferedWriter? = null
    private var recording = false
    private var rows = 0
    private var dropped = 0L
    private var bytesEst = BleConstants.CSV_HEADER.length.toLong() + 1L
    private var lastSeq = 0L
    private var startWallMs = 0L
    private var elapsedBaseSec = 0L
    private var profile = "ECU"
    private var unFlushedCount = 0

    private val recentArrivalMs = ArrayDeque<Long>()

    init {
        restoreCacheStatsIfPresent()
    }

    private fun restoreCacheStatsIfPresent() {
        val f = cacheFile
        if (!f.exists() || f.length() <= BleConstants.CSV_HEADER.length) return
        val lines = f.readLines()
        val dataRows = (lines.size - 1).coerceAtLeast(0)
        if (dataRows > 0) {
            rows = dataRows
            bytesEst = f.length()
        }
    }

    fun hasRecoveredSession(): Boolean = !recording && rows > 0 && cacheFile.exists()

    @Synchronized
    fun getStats(): RecorderStats {
        val now = System.currentTimeMillis()
        while (recentArrivalMs.isNotEmpty() && now - recentArrivalMs.first() > 3000L) {
            recentArrivalMs.removeFirst()
        }
        val hz = if (recording && recentArrivalMs.size >= 2) {
            val dtSec = (recentArrivalMs.last() - recentArrivalMs.first()) / 1000.0f
            if (dtSec > 0.25f) (recentArrivalMs.size - 1) / dtSec else 0f
        } else {
            0f
        }
        val dur = elapsedBaseSec + if (recording && startWallMs > 0L) (now - startWallMs) / 1000L else 0L
        return RecorderStats(
            isRecording = recording,
            rowCount = rows,
            droppedSeq = dropped,
            estimatedBytes = bytesEst,
            actualHz = hz,
            durationSec = dur,
            activeProfile = profile
        )
    }

    @Synchronized
    fun startRecording(currentProfile: String) {
        if (recording) return
        if (currentProfile.isNotBlank() && currentProfile != "OFFLINE") {
            profile = sanitizeProfile(currentProfile)
        }

        val appendExisting = cacheFile.exists() && rows > 0
        if (!appendExisting) {
            cacheFile.writeText(BleConstants.CSV_HEADER + "\n", Charsets.UTF_8)
            rows = 0
            dropped = 0L
            bytesEst = BleConstants.CSV_HEADER.length.toLong() + 1L
            elapsedBaseSec = 0L
        }

        writer = BufferedWriter(FileWriter(cacheFile, true))
        lastSeq = 0L
        recentArrivalMs.clear()
        startWallMs = System.currentTimeMillis()
        unFlushedCount = 0
        recording = true
    }

    @Synchronized
    fun appendFrame(frame: TelemetryFrame) {
        if (!recording) return
        if (frame.csv13Line.isBlank()) return

        if (frame.profile.isNotBlank() && frame.profile != "OFFLINE") {
            profile = sanitizeProfile(frame.profile)
        }

        if (lastSeq > 0L && frame.seq > lastSeq + 1L) {
            dropped += (frame.seq - lastSeq - 1L)
        }
        if (frame.seq > 0L) {

            if (frame.seq == lastSeq) return
            lastSeq = frame.seq
        }

        try {
            writer?.write(frame.csv13Line)
            writer?.newLine()
            rows++
            bytesEst += frame.csv13Line.length.toLong() + 1L
            unFlushedCount++
            recentArrivalMs.addLast(System.currentTimeMillis())

            if (unFlushedCount >= FLUSH_EVERY_ROWS) {
                writer?.flush()
                unFlushedCount = 0
            }
        } catch (_: Exception) {
        }
    }

    @Synchronized
    fun stopRecording() {
        if (!recording) return
        val now = System.currentTimeMillis()
        if (startWallMs > 0L) {
            elapsedBaseSec += (now - startWallMs) / 1000L
        }
        recording = false
        startWallMs = 0L
        recentArrivalMs.clear()
        try {
            writer?.flush()
            writer?.close()
        } catch (_: Exception) {
        }
        writer = null
    }

    @Synchronized
    fun clearCurrentSession(): Boolean {
        if (recording) return false
        try {
            writer?.close()
        } catch (_: Exception) {
        }
        writer = null
        if (cacheFile.exists()) {
            cacheFile.delete()
        }
        rows = 0
        dropped = 0L
        bytesEst = BleConstants.CSV_HEADER.length.toLong() + 1L
        lastSeq = 0L
        elapsedBaseSec = 0L
        startWallMs = 0L
        recentArrivalMs.clear()
        return true
    }

    @Synchronized
    fun exportCurrentSession(): ExportResult {
        if (rows <= 0 || !cacheFile.exists()) {
            return ExportResult(ok = false, error = "Belum ada data rekaman untuk diekspor.")
        }
        try {
            writer?.flush()
        } catch (_: Exception) {
        }

        val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val fileName = "speed32_${sanitizeProfile(profile)}_$ts.csv"
        val csvBytes = cacheFile.readBytes()

        val localCopy = File(exportsDir, fileName)
        localCopy.writeBytes(csvBytes)

        return try {
            val publicLoc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                    put(MediaStore.MediaColumns.MIME_TYPE, "text/csv")
                    put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/SPEED32")
                }
                val resolver = appContext.contentResolver
                val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?: throw IllegalStateException("MediaStore insert gagal")
                resolver.openOutputStream(uri)?.use { out ->
                    out.write(csvBytes)
                    out.flush()
                } ?: throw IllegalStateException("Gagal membuka OutputStream MediaStore")
                "Downloads/SPEED32/$fileName"
            } else {
                @Suppress("DEPRECATION")
                val dlDir = File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                    "SPEED32"
                ).apply { mkdirs() }
                val dest = File(dlDir, fileName)
                FileOutputStream(dest).use { it.write(csvBytes) }
                dest.absolutePath
            }

            ExportResult(
                ok = true,
                fileName = fileName,
                publicLocation = publicLoc,
                localCopy = localCopy
            )
        } catch (e: Exception) {

            ExportResult(
                ok = true,
                fileName = fileName,
                publicLocation = "Internal App (gunakan Share CSV): ${e.message}",
                localCopy = localCopy
            )
        }
    }

    fun getShareUri(file: File): Uri {
        return FileProvider.getUriForFile(
            appContext,
            "${appContext.packageName}.fileprovider",
            file
        )
    }

    fun listSavedFiles(): List<SavedCsvFile> {
        val files = exportsDir.listFiles { f -> f.isFile && f.name.endsWith(".csv") } ?: return emptyList()
        return files
            .sortedByDescending { it.lastModified() }
            .map {
                SavedCsvFile(
                    name = it.name,
                    absolutePath = it.absolutePath,
                    sizeBytes = it.length(),
                    lastModifiedMs = it.lastModified()
                )
            }
    }

    fun deleteSavedFile(item: SavedCsvFile): Boolean {
        val f = File(item.absolutePath)
        return if (f.exists()) f.delete() else false
    }

    fun clearAllSavedFiles(): Int {
        val files = exportsDir.listFiles { f -> f.isFile && f.name.endsWith(".csv") } ?: return 0
        var deleted = 0
        for (f in files) {
            if (f.delete()) deleted++
        }
        return deleted
    }

    private fun sanitizeProfile(raw: String): String {
        val cleaned = raw.replace(Regex("[^A-Za-z0-9_-]"), "")
        return cleaned.ifEmpty { "ECU" }
    }
}
