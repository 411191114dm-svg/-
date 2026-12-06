package com.homecloud.tvbox.storage

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.system.Os
import androidx.documentfile.provider.DocumentFile
import com.homecloud.shared.ApiHeaders
import java.io.File
import java.io.FileOutputStream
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
        resolveDirectRoot(treeUriString)?.let { dir ->
            if (dir.exists() && dir.isDirectory && dir.totalSpace > 0L) {
                return UsbSpaceInfo(
                    ready = true,
                    freeBytes = dir.usableSpace,
                    totalBytes = dir.totalSpace
                )
            }
        }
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

    // ponytail: single lock serializes concurrent directory creation from up to 3 phones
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

        val safePhone = sanitizeSegment(phoneName.ifBlank { "Phone" })
        val safeSource = sanitizeSegment(sourceFolder.ifBlank { "Camera" })
        val date = Date(if (dateTakenMs > 0) dateTakenMs else System.currentTimeMillis())
        val year = SimpleDateFormat("yyyy", Locale.US).format(date)
        val month = SimpleDateFormat("MM", Locale.US).format(date)
        val safeName = sanitizeFilename(fileName)

        // Prefer direct /storage/<uuid> File I/O on Android TV boxes (avoids Android 9 ext4 SAF bug & 10x faster)
        val directRoot = resolveDirectRoot(treeUriString)
        if (directRoot != null && directRoot.exists()) {
            val directAttempt = saveViaDirectFile(
                directRoot = directRoot,
                safePhone = safePhone,
                safeSource = safeSource,
                year = year,
                month = month,
                safeName = safeName,
                expectedSha256 = expectedSha256,
                inputStream = inputStream
            )
            if (directAttempt != null) return directAttempt
        }

        return saveViaSaf(
            treeUriString = treeUriString,
            safePhone = safePhone,
            safeSource = safeSource,
            year = year,
            month = month,
            safeName = safeName,
            mimeType = mimeType,
            expectedSha256 = expectedSha256,
            inputStream = inputStream
        )
    }

    private fun resolveDirectRoot(treeUriString: String): File? = runCatching {
        val uri = Uri.parse(treeUriString)
        val docId = DocumentsContract.getTreeDocumentId(uri) // e.g. "b9dcdfdf-...:SubFolder"
        val parts = docId.split(":", limit = 2)
        val volumeId = parts[0]
        val rel = parts.getOrNull(1).orEmpty().trim('/')
        val base = if (volumeId.equals("primary", ignoreCase = true)) {
            File("/storage/emulated/0")
        } else {
            File("/storage/$volumeId")
        }
        if (rel.isEmpty()) base else File(base, rel)
    }.getOrNull()

    private fun saveViaDirectFile(
        directRoot: File,
        safePhone: String,
        safeSource: String,
        year: String,
        month: String,
        safeName: String,
        expectedSha256: String,
        inputStream: InputStream
    ): Result<SavedFileResult>? {
        val monthDir = File(directRoot, "$safePhone/$safeSource/$year/$month")
        if (!monthDir.exists() && !monthDir.mkdirs()) {
            return null // Fallback to SAF if direct mkdirs is restricted on newer Android
        }
        val targetName = resolveUniqueFileName(monthDir, safeName)
        val targetFile = File(monthDir, targetName)
        val digest = MessageDigest.getInstance("SHA-256")
        var totalWritten = 0L

        return try {
            FileOutputStream(targetFile).use { out ->
                val buffer = ByteArray(64 * 1024)
                var read: Int
                while (inputStream.read(buffer).also { read = it } != -1) {
                    out.write(buffer, 0, read)
                    digest.update(buffer, 0, read)
                    totalWritten += read
                }
                out.fd.sync()
            }

            if (totalWritten == 0L) {
                targetFile.delete()
                return Result.failure(IllegalStateException("Получен пустой файл (0 байт)"))
            }

            val actualHash = digest.digest().joinToString("") { "%02x".format(it) }
            if (expectedSha256.isNotBlank() && !actualHash.equals(expectedSha256, ignoreCase = true)) {
                targetFile.delete()
                return Result.failure(IllegalStateException("Ошибка сверки SHA-256"))
            }

            val relPath = "$safePhone/$safeSource/$year/$month/$targetName"
            Result.success(
                SavedFileResult(
                    documentUri = Uri.fromFile(targetFile).toString(),
                    relativePath = relPath,
                    sizeBytes = totalWritten,
                    actualSha256 = actualHash
                )
            )
        } catch (e: Exception) {
            runCatching { targetFile.delete() }
            Result.failure(e)
        }
    }

    private fun saveViaSaf(
        treeUriString: String,
        safePhone: String,
        safeSource: String,
        year: String,
        month: String,
        safeName: String,
        mimeType: String,
        expectedSha256: String,
        inputStream: InputStream
    ): Result<SavedFileResult> {
        val root = DocumentFile.fromTreeUri(context, Uri.parse(treeUriString))
            ?: return Result.failure(IllegalStateException("Не удалось открыть корень флешки"))

        val monthDir = getOrCreateSafDir(root, listOf(safePhone, safeSource, year, month))
            ?: return Result.failure(IllegalStateException("Не удалось создать папку на флешке"))

        val targetName = resolveUniqueSafName(monthDir, safeName)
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

    private fun getOrCreateSafDir(root: DocumentFile, segments: List<String>): DocumentFile? {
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

    private fun resolveUniqueFileName(dir: File, name: String): String {
        if (!File(dir, name).exists()) return name
        val dot = name.lastIndexOf('.')
        val base = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        var index = 1
        while (File(dir, "${base}_$index$ext").exists()) {
            index++
        }
        return "${base}_$index$ext"
    }

    private fun resolveUniqueSafName(dir: DocumentFile, name: String): String {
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
