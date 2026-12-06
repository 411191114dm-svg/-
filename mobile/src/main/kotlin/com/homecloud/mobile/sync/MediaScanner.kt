package com.homecloud.mobile.sync

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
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
        return result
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
        val projection = arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.MIME_TYPE,
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.DATE_TAKEN,
            MediaStore.MediaColumns.DATE_MODIFIED,
            pathCol
        )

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

            while (cursor.moveToNext()) {
                val relPath = cursor.getString(pathIdx).orEmpty()
                if (!relPath.contains("DCIM/Camera", ignoreCase = true) &&
                    !relPath.contains("DCIM\\Camera", ignoreCase = true)
                ) {
                    continue
                }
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

    fun scanCustomFolders(folders: List<CustomFolderSource>): List<LocalMediaItem> {
        val result = mutableListOf<LocalMediaItem>()
        for (folder in folders) {
            val root = DocumentFile.fromTreeUri(context, Uri.parse(folder.treeUri)) ?: continue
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
        if (depth > 2) return
        for (child in dir.listFiles()) {
            if (child.isDirectory) {
                collectFromDocumentDir(child, sourceLabel, cleanable, out, depth + 1)
            } else if (child.isFile) {
                val mime = child.type.orEmpty()
                if (!mime.startsWith("image/") && !mime.startsWith("video/")) continue
                val size = child.length()
                if (size <= 0L) continue
                out += LocalMediaItem(
                    uri = child.uri,
                    fileName = child.name ?: "file_${child.lastModified()}",
                    mimeType = mime,
                    sizeBytes = size,
                    dateTakenMs = child.lastModified(),
                    sourceFolder = sourceLabel,
                    cleanable = cleanable
                )
            }
        }
    }
}
