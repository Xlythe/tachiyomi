package eu.kanade.tachiyomi.data.download

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import com.hippo.unifile.UniFile

internal data class DownloadDirectoryEntry(
    val name: String,
    val uri: Uri,
    val isDirectory: Boolean,
    val isFile: Boolean,
    val mimeType: String?,
    val length: Long = 0,
    val modified: Long = 0,
)

/** Fetch names and file types together. UniFile otherwise queries each SAF entry for its type. */
internal fun UniFile.downloadEntries(
    context: Context,
    includeFileTypes: Boolean = false,
): List<DownloadDirectoryEntry>? {
    val folder = uri
    if (DocumentsContract.isTreeUri(folder) && DocumentsContract.isDocumentUri(context, folder)) {
        try {
            val documentId = DocumentsContract.getDocumentId(folder)
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(folder, documentId)
            val columns = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE)
            val projection = if (includeFileTypes) {
                columns + arrayOf(Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED)
            } else {
                columns
            }
            val rows = context.contentResolver.query(children, projection, null, null, null) ?: return null
            val entries = rows.use { cursor ->
                val loading = cursor.extras.getBoolean(DocumentsContract.EXTRA_LOADING)
                if (loading) return null
                if (columns.any { cursor.getColumnIndex(it) < 0 }) return@use null
                val id = cursor.getColumnIndexOrThrow(Document.COLUMN_DOCUMENT_ID)
                val name = cursor.getColumnIndexOrThrow(Document.COLUMN_DISPLAY_NAME)
                val type = cursor.getColumnIndexOrThrow(Document.COLUMN_MIME_TYPE)
                val sizeIndex = cursor.getColumnIndex(Document.COLUMN_SIZE)
                val modifiedIndex = cursor.getColumnIndex(Document.COLUMN_LAST_MODIFIED)
                buildList<DownloadDirectoryEntry> {
                    while (cursor.moveToNext()) {
                        val childId = cursor.getString(id) ?: continue
                        val displayName = cursor.getString(name)?.takeIf { it.isNotBlank() } ?: continue
                        val mime = cursor.getString(type) ?: continue
                        val child = DocumentsContract.buildDocumentUriUsingTree(folder, childId)
                        val directory = mime == Document.MIME_TYPE_DIR
                        val length = if (sizeIndex >= 0) cursor.getLong(sizeIndex) else 0L
                        val modified = if (modifiedIndex >= 0) cursor.getLong(modifiedIndex) else 0L
                        add(DownloadDirectoryEntry(displayName, child, directory, !directory, mime, length, modified))
                    }
                }
            }
            if (entries != null) return entries
        } catch (_: IllegalArgumentException) {
            // Some document providers do not accept a projection with file types.
        } catch (_: UnsupportedOperationException) {
            // Fall back to the provider's normal directory operations.
        } catch (_: SecurityException) {
            return null
        }
    }
    return listFiles()?.mapNotNull { file ->
        val name = file.name?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
        val directory = file.isDirectory
        DownloadDirectoryEntry(
            name,
            file.uri,
            directory,
            !directory && file.isFile,
            if (includeFileTypes) file.type else null,
            if (includeFileTypes) file.length() else 0L,
            if (includeFileTypes) file.lastModified() else 0L,
        )
    }
}
