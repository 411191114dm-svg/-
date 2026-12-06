package com.homecloud.tvbox.storage

import android.content.Context
import android.net.Uri
import android.system.Os
import androidx.documentfile.provider.DocumentFile
import com.homecloud.shared.ApiHeaders
import java.io.InputStream
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class UsbSpaceInfo(
    val ready: Boolean,
    val freeBytes: Long = 0,
    val totalBytes: Long = 0
)

data class SavedFileResult(
    val documentUri: String,
    val relativePath: String,
    val sizeBytes: Long,
    val actualSha256: String
)

class UsbStorageManager(private val context: Context) {

    fun getSpaceInfo(treeUriString: String?): UsbSpaceInfo {
        if (treeUriString.isNullOrBlank()) return UsbSpaceInfo(ready = false)
        return try {
            val uri = Uri.parse(treeUriString)
            val root = DocumentFile.fromTreeUri(context, uri) ?: return UsbSpaceInfo(ready = false)
            if (!root.exists() || !root.canWrite()) return UsbSpaceInfo(ready = false)

            context.contentResolver.openFileDescriptor(root.uri, "r")?.use { pfd ->
                val stat = Os.fstatvfs(pfd.fileDescriptor)
                val free = stat.f_bavail * stat.f_frsize
                val total = stat.f_blocks * stat.f_frsize
                UsbSpaceInfo(ready = true, freeBytes = free, totalBytes = total)
            } ?: UsbSpaceInfo(ready = true)
        } catch (_: Exception) {
            UsbSpaceInfo(ready = false)
        }
    }

    @Synchronized
    fun saveStream(
        treeUriString: String,
        phoneName: String,
        sourceFolder: String,
        fileName: String,
        mimeType: String,
        dateTakenMs: Long,
        expectedSha256: String,
        inputStream: InputStream
    ): Result<SavedFileResult> {
        val space = getSpaceInfo(treeUriString)
        if (!space.ready) {
            return Result.failure(IllegalStateException("Флешка отключена или недоступна для записи"))
        }
        if (space.totalBytes > 0 && space.freeBytes < ApiHeaders.MIN_FREE_BYTES) {
            return Result.failure(IllegalStateException("Флешка заполнена (свободно < 100 МБ)"))
        }

        val root = DocumentFile.fromTreeUri(context, Uri.parse(treeUriString))
            ?: return Result.failure(IllegalStateException("Не удалось открыть корень флешки"))

        val safePhone = sanitizeSegment(phoneName.ifBlank { "Phone" })
        val safeSource = sanitizeSegment(sourceFolder.ifBlank { "Camera" })
        val date = Date(if (dateTakenMs > 0) dateTakenMs else System.currentTimeMillis())
        val year = SimpleDateFormat("yyyy", Locale.US).format(date)
        val month = SimpleDateFormat("MM", Locale.US).format(date)

        val monthDir = getOrCreateDir(root, listOf(safePhone, safeSource, year, month))
            ?: return Result.failure(IllegalStateException("Не удалось создать папку на флешке"))

        val targetName = resolveUniqueName(monthDir, sanitizeFilename(fileName))
        // "*/*" prevents ExternalStorageProvider on Android 9 from appending bogus ".bin" to HEIC/MOV
        val targetDoc = monthDir.createFile("*/*", targetName)
            ?: monthDir.createFile(mimeType.ifBlank { "application/octet-stream" }, targetName)
            ?: return Result.failure(IllegalStateException("Не удалось создать файл на флешке"))

        val digest = MessageDigest.getInstance("SHA-256")
        var totalWritten = 0L

        return try {
            context.contentResolver.openOutputStream(targetDoc.uri)?.use { out ->
                val buffer = ByteArray(64 * 1024)
                var read: Int
                while (inputStream.read(buffer).also { read = it } != -1) {
                    out.write(buffer, 0, read)
                    digest.update(buffer, 0, read)
                    totalWritten += read
                }
                out.flush()
            } ?: run {
                targetDoc.delete()
                return Result.failure(IllegalStateException("Не удалось открыть поток записи на флешке"))
            }

            if (totalWritten == 0L) {
                targetDoc.delete()
                return Result.failure(IllegalStateException("Получен пустой файл (0 байт)"))
            }

            val actualHash = digest.digest().joinToString("") { "%02x".format(it) }
            if (expectedSha256.isNotBlank() && !actualHash.equals(expectedSha256, ignoreCase = true)) {
                targetDoc.delete()
                return Result.failure(IllegalStateException("Ошибка сверки SHA-256"))
            }

            val actualName = targetDoc.name ?: targetName
            val relPath = "$safePhone/$safeSource/$year/$month/$actualName"
            Result.success(
                SavedFileResult(
                    documentUri = targetDoc.uri.toString(),
                    relativePath = relPath,
                    sizeBytes = totalWritten,
                    actualSha256 = actualHash
                )
            )
        } catch (e: Exception) {
            runCatching { targetDoc.delete() }
            Result.failure(e)
        }
    }

    private fun getOrCreateDir(root: DocumentFile, segments: List<String>): DocumentFile? {
        var current = root
        for (segment in segments) {
            val existing = current.findFile(segment)
            current = if (existing != null && existing.isDirectory) {
                existing
            } else {
                current.createDirectory(segment) ?: return null
            }
        }
        return current
    }

    private fun resolveUniqueName(dir: DocumentFile, name: String): String {
        if (dir.findFile(name) == null) return name
        val dot = name.lastIndexOf('.')
        val base = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        var index = 1
        while (dir.findFile("${base}_$index$ext") != null) {
            index++
        }
        return "${base}_$index$ext"
    }

    private fun sanitizeSegment(input: String): String =
        input.replace(Regex("[^a-zA-Z0-9а-яА-ЯёЁ._ -]"), "_").trim().take(40).ifBlank { "Folder" }

    private fun sanitizeFilename(input: String): String =
        input.replace(Regex("[/\\\\:*?\"<>|]"), "_").trim().ifBlank { "file_${System.currentTimeMillis()}" }
}
