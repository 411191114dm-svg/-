package com.homecloud.mobile.sync

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.core.content.ContextCompat
import androidx.documentfile.provider.DocumentFile
import com.homecloud.mobile.data.CustomFolderSource

data class LocalMediaItem(
    val uri: Uri,
    val fileName: String,
    val mimeType: String,
    val sizeBytes: Long,
    val dateTakenMs: Long,
    val sourceFolder: String,
    val cleanable: Boolean
)

class MediaScanner(private val context: Context) {

    fun scanCameraMedia(): List<LocalMediaItem> {
        if (!hasMediaPermission(context)) return emptyList()
        val result = mutableListOf<LocalMediaItem>()
        scanMediaStoreTable(
            contentUri = MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            defaultMime = "image/jpeg",
            out = result
        )
        scanMediaStoreTable(
            contentUri = MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
            defaultMime = "video/mp4",
            out = result
        )
        return result.sortedByDescending { it.dateTakenMs }
    }

    private fun scanMediaStoreTable(
        contentUri: Uri,
        defaultMime: String,
        out: MutableList<LocalMediaItem>
    ) {
        val pathCol = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            MediaStore.MediaColumns.RELATIVE_PATH
        } else {
            MediaStore.MediaColumns.DATA
        }
        val bucketCol = MediaStore.MediaColumns.BUCKET_DISPLAY_NAME
        val projection = arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.MIME_TYPE,
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.DATE_TAKEN,
            MediaStore.MediaColumns.DATE_MODIFIED,
            pathCol,
            bucketCol
        )

        runCatching {
            context.contentResolver.query(
                contentUri,
                projection,
                null,
                null,
                "${MediaStore.MediaColumns.DATE_MODIFIED} DESC"
            )?.use { cursor ->
                val idIdx = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
                val nameIdx = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
                val mimeIdx = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.MIME_TYPE)
                val sizeIdx = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)
                val takenIdx = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_TAKEN)
                val modIdx = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_MODIFIED)
                val pathIdx = cursor.getColumnIndexOrThrow(pathCol)
                val bucketIdx = cursor.getColumnIndex(bucketCol)

                while (cursor.moveToNext()) {
                    val relPath = cursor.getString(pathIdx).orEmpty().replace('\\', '/')
                    val bucket = if (bucketIdx >= 0) cursor.getString(bucketIdx).orEmpty() else ""
                    if (relPath.contains("/.", ignoreCase = true) ||
                        relPath.startsWith(".", ignoreCase = true) ||
                        relPath.contains(".thumbnails", ignoreCase = true)
                    ) {
                        continue
                    }

                    val isCamera = relPath.contains("DCIM/", ignoreCase = true) ||
                        bucket.equals("Camera", ignoreCase = true) ||
                        bucket.equals("Камера", ignoreCase = true) ||
                        bucket.equals("100ANDRO", ignoreCase = true) ||
                        bucket.equals("100MEDIA", ignoreCase = true)

                    if (!isCamera) continue

                    val id = cursor.getLong(idIdx)
                    val size = cursor.getLong(sizeIdx)
                    if (size <= 0L) continue
                    val dateTaken = cursor.getLong(takenIdx).takeIf { it > 0L }
                        ?: (cursor.getLong(modIdx) * 1000L)

                    out += LocalMediaItem(
                        uri = ContentUris.withAppendedId(contentUri, id),
                        fileName = cursor.getString(nameIdx) ?: "media_$id",
                        mimeType = cursor.getString(mimeIdx) ?: defaultMime,
                        sizeBytes = size,
                        dateTakenMs = dateTaken,
                        sourceFolder = "Camera",
                        cleanable = true
                    )
                }
            }
        }
    }

    fun scanCustomFolders(folders: List<CustomFolderSource>): List<LocalMediaItem> {
        val result = mutableListOf<LocalMediaItem>()
        for (folder in folders) {
            val root = runCatching {
                DocumentFile.fromTreeUri(context, Uri.parse(folder.treeUri))
            }.getOrNull() ?: continue
            collectFromDocumentDir(root, folder.label, folder.cleanable, result, depth = 0)
        }
        return result
    }

    private fun collectFromDocumentDir(
        dir: DocumentFile,
        sourceLabel: String,
        cleanable: Boolean,
        out: MutableList<LocalMediaItem>,
        depth: Int
    ) {
        if (depth > 5) return
        val children = runCatching { dir.listFiles() }.getOrNull() ?: return
        for (child in children) {
            val name = child.name.orEmpty()
            if (name.startsWith(".")) continue
            if (child.isDirectory) {
                collectFromDocumentDir(child, sourceLabel, cleanable, out, depth + 1)
            } else if (child.isFile) {
                val mime = child.type.orEmpty()
                val resolvedMime = when {
                    mime.startsWith("image/") || mime.startsWith("video/") -> mime
                    else -> guessMediaMime(name) ?: continue
                }
                val size = child.length()
                if (size <= 0L) continue
                out += LocalMediaItem(
                    uri = child.uri,
                    fileName = name.ifBlank { "file_${child.lastModified()}" },
                    mimeType = resolvedMime,
                    sizeBytes = size,
                    dateTakenMs = child.lastModified(),
                    sourceFolder = sourceLabel,
                    cleanable = cleanable
                )
            }
        }
    }

    companion object {
        private val IMAGE_EXTS = setOf("jpg", "jpeg", "png", "heic", "heif", "webp", "gif", "dng", "raw")
        private val VIDEO_EXTS = setOf("mp4", "mov", "mkv", "3gp", "avi", "webm", "m4v")

        fun guessMediaMime(name: String): String? {
            val ext = name.substringAfterLast('.', "").lowercase()
            return when {
                ext in IMAGE_EXTS -> if (ext == "jpg") "image/jpeg" else "image/$ext"
                ext in VIDEO_EXTS -> "video/$ext"
                else -> null
            }
        }

        fun hasMediaPermission(context: Context): Boolean {
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val img = ContextCompat.checkSelfPermission(
                    context, Manifest.permission.READ_MEDIA_IMAGES
                ) == PackageManager.PERMISSION_GRANTED
                val vid = ContextCompat.checkSelfPermission(
                    context, Manifest.permission.READ_MEDIA_VIDEO
                ) == PackageManager.PERMISSION_GRANTED
                val partial = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    ContextCompat.checkSelfPermission(
                        context, Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED
                    ) == PackageManager.PERMISSION_GRANTED
                } else false
                img || vid || partial
            } else {
                ContextCompat.checkSelfPermission(
                    context, Manifest.permission.READ_EXTERNAL_STORAGE
                ) == PackageManager.PERMISSION_GRANTED
            }
        }
    }
}
