package com.immichpicker.app.provider

import android.content.res.AssetFileDescriptor
import android.database.Cursor
import android.database.MatrixCursor
import android.graphics.Point
import android.net.Uri
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract.Document
import android.provider.DocumentsContract.Root
import android.provider.DocumentsProvider
import android.util.Base64
import com.immichpicker.app.ImmichPickerApplication
import com.immichpicker.app.R
import com.immichpicker.app.data.model.MediaItem
import com.immichpicker.app.data.model.MediaSource
import com.immichpicker.app.data.model.SearchMode
import com.immichpicker.app.data.repository.MediaRepository
import kotlinx.coroutines.runBlocking
import java.io.File
import java.io.FileNotFoundException

/**
 * Storage Access Framework (SAF) DocumentsProvider exposing the unified Immich + Local library
 * to Android's system file picker and ColorOS Photo Picker "Browse" menu.
 */
class ImmichDocumentsProvider : DocumentsProvider() {

    private val defaultRootProjection = arrayOf(
        Root.COLUMN_ROOT_ID,
        Root.COLUMN_MIME_TYPES,
        Root.COLUMN_FLAGS,
        Root.COLUMN_ICON,
        Root.COLUMN_TITLE,
        Root.COLUMN_SUMMARY,
        Root.COLUMN_DOCUMENT_ID
    )

    private val defaultDocumentProjection = arrayOf(
        Document.COLUMN_DOCUMENT_ID,
        Document.COLUMN_MIME_TYPE,
        Document.COLUMN_DISPLAY_NAME,
        Document.COLUMN_LAST_MODIFIED,
        Document.COLUMN_FLAGS,
        Document.COLUMN_SIZE
    )

    override fun onCreate(): Boolean = true

    private fun appOrNull(): ImmichPickerApplication? =
        context?.applicationContext as? ImmichPickerApplication

    override fun queryRoots(projection: Array<out String>?): Cursor {
        val result = MatrixCursor(projection ?: defaultRootProjection)
        val app = appOrNull() ?: return result
        val config = app.preferences.config.value

        val summary = when {
            config.userEmail.isNotBlank() -> config.userEmail
            config.serverUrl.isNotBlank() -> config.serverUrl.removePrefix("https://").removePrefix("http://")
            else -> "Local device media (configure Immich in app)"
        }

        result.newRow().apply {
            add(Root.COLUMN_ROOT_ID, ROOT_ID)
            add(Root.COLUMN_DOCUMENT_ID, DOC_ROOT)
            add(Root.COLUMN_TITLE, context?.getString(R.string.app_name) ?: "Immich Picker")
            add(Root.COLUMN_SUMMARY, summary)
            add(
                Root.COLUMN_FLAGS,
                Root.FLAG_SUPPORTS_SEARCH or Root.FLAG_SUPPORTS_IS_CHILD
            )
            add(Root.COLUMN_MIME_TYPES, "image/*\nvideo/*")
            add(Root.COLUMN_ICON, R.mipmap.ic_launcher)
        }
        return result
    }

    override fun queryDocument(documentId: String, projection: Array<out String>?): Cursor {
        val result = MatrixCursor(projection ?: defaultDocumentProjection)
        when {
            documentId == DOC_ROOT -> addDirectoryRow(result, DOC_ROOT, "Immich Media")
            documentId == DOC_ALL -> addDirectoryRow(result, DOC_ALL, "All Photos & Videos")
            documentId == DOC_FAVORITES -> addDirectoryRow(result, DOC_FAVORITES, "Favorites")
            documentId == DOC_ALBUMS -> addDirectoryRow(result, DOC_ALBUMS, "Remote Albums")
            documentId == DOC_PEOPLE -> addDirectoryRow(result, DOC_PEOPLE, "People")
            documentId == DOC_LOCAL -> addDirectoryRow(result, DOC_LOCAL, "Device Folders")
            documentId.startsWith(PREFIX_ALBUM) -> {
                val label = decodeSuffix(documentId.removePrefix(PREFIX_ALBUM)).second
                addDirectoryRow(result, documentId, label)
            }
            documentId.startsWith(PREFIX_PERSON) -> {
                val label = decodeSuffix(documentId.removePrefix(PREFIX_PERSON)).second
                addDirectoryRow(result, documentId, label)
            }
            documentId.startsWith(PREFIX_BUCKET) -> {
                val label = decodeSuffix(documentId.removePrefix(PREFIX_BUCKET)).second
                addDirectoryRow(result, documentId, label)
            }
            documentId.startsWith(PREFIX_REMOTE) -> {
                val meta = decodeAssetDocId(documentId.removePrefix(PREFIX_REMOTE))
                addFileRow(result, documentId, meta.displayName, meta.mimeType, meta.sizeBytes, meta.timestampMs)
            }
            documentId.startsWith(PREFIX_LOCAL) -> {
                val meta = decodeAssetDocId(documentId.removePrefix(PREFIX_LOCAL))
                addFileRow(result, documentId, meta.displayName, meta.mimeType, meta.sizeBytes, meta.timestampMs)
            }
        }
        return result
    }

    override fun queryChildDocuments(
        parentDocumentId: String,
        projection: Array<out String>?,
        sortOrder: String?
    ): Cursor {
        val result = MatrixCursor(projection ?: defaultDocumentProjection)
        val app = appOrNull() ?: return result
        val repo = app.repository

        runBlocking {
            when {
                parentDocumentId == DOC_ROOT -> {
                    addDirectoryRow(result, DOC_ALL, "All Photos & Videos (No Duplicates)")
                    addDirectoryRow(result, DOC_FAVORITES, "Favorites")
                    addDirectoryRow(result, DOC_ALBUMS, "Remote Albums")
                    addDirectoryRow(result, DOC_PEOPLE, "People")
                    addDirectoryRow(result, DOC_LOCAL, "Device Folders")
                }

                parentDocumentId == DOC_ALL -> {
                    val local = repo.loadLocalMedia()
                    val remote = repo.fetchRemoteTimelinePage(page = 1, pageSize = 250).items
                    val merged = repo.mergeTimeline(remote, local)
                    merged.forEach { addMediaItemRow(result, it) }
                }

                parentDocumentId == DOC_FAVORITES -> {
                    val localFavs = repo.loadLocalMedia().filter { it.isFavorite }
                    val remoteFavs = repo.fetchRemoteFavoritesPage(page = 1, pageSize = 250).items
                    val merged = repo.mergeTimeline(remoteFavs, localFavs)
                    merged.forEach { addMediaItemRow(result, it) }
                }

                parentDocumentId == DOC_ALBUMS -> {
                    val albums = repo.loadRemoteAlbums().getOrDefault(emptyList())
                    albums.forEach { album ->
                        val docId = PREFIX_ALBUM + encodePair(album.id, album.name)
                        addDirectoryRow(result, docId, "${album.name} (${album.assetCount})")
                    }
                }

                parentDocumentId == DOC_PEOPLE -> {
                    val people = repo.loadPeople().getOrDefault(emptyList())
                    people.forEach { person ->
                        val docId = PREFIX_PERSON + encodePair(person.id, person.displayName)
                        addDirectoryRow(result, docId, person.displayName)
                    }
                }

                parentDocumentId == DOC_LOCAL -> {
                    val folders = repo.getLocalFolders()
                    folders.forEach { folder ->
                        val docId = PREFIX_BUCKET + encodePair(folder.bucketId, folder.name)
                        addDirectoryRow(result, docId, "${folder.name} (${folder.count})")
                    }
                }

                parentDocumentId.startsWith(PREFIX_ALBUM) -> {
                    val (albumId, _) = decodeSuffix(parentDocumentId.removePrefix(PREFIX_ALBUM))
                    val page = repo.loadAlbumAssets(albumId, page = 1)
                    page.items.forEach { addMediaItemRow(result, it) }
                }

                parentDocumentId.startsWith(PREFIX_PERSON) -> {
                    val (personId, _) = decodeSuffix(parentDocumentId.removePrefix(PREFIX_PERSON))
                    val page = repo.loadPersonAssets(personId, page = 1)
                    page.items.forEach { addMediaItemRow(result, it) }
                }

                parentDocumentId.startsWith(PREFIX_BUCKET) -> {
                    val (bucketId, _) = decodeSuffix(parentDocumentId.removePrefix(PREFIX_BUCKET))
                    val items = repo.getLocalItemsInFolder(bucketId)
                    items.forEach { addMediaItemRow(result, it) }
                }
            }
        }
        return result
    }

    override fun querySearchDocuments(
        rootId: String,
        query: String,
        projection: Array<out String>?
    ): Cursor {
        val result = MatrixCursor(projection ?: defaultDocumentProjection)
        val app = appOrNull() ?: return result
        runBlocking {
            val search = app.repository.searchUnified(
                query = query,
                mode = SearchMode.SMART,
                maxRemoteResults = MediaRepository.SYSTEM_PICKER_SEARCH_LIMIT
            )
            search.items.forEach { addMediaItemRow(result, it) }
        }
        return result
    }

    override fun openDocumentThumbnail(
        documentId: String,
        sizeHint: Point?,
        signal: CancellationSignal?
    ): AssetFileDescriptor {
        val app = appOrNull() ?: throw FileNotFoundException("App not initialized")
        val ctx = context ?: throw FileNotFoundException("No context")

        if (documentId.startsWith(PREFIX_LOCAL)) {
            val meta = decodeAssetDocId(documentId.removePrefix(PREFIX_LOCAL))
            val localUri = Uri.parse(meta.id)
            return ctx.contentResolver.openAssetFileDescriptor(localUri, "r")
                ?: throw FileNotFoundException("Local thumbnail unavailable")
        }

        if (documentId.startsWith(PREFIX_REMOTE)) {
            val meta = decodeAssetDocId(documentId.removePrefix(PREFIX_REMOTE))
            val thumbDir = File(ctx.cacheDir, "immich_doc_thumbs").apply { mkdirs() }
            val thumbFile = File(thumbDir, "${meta.id}.jpg")
            if (!thumbFile.exists() || thumbFile.length() == 0L) {
                val bytes = app.apiClient.fetchThumbnailBytesSync(meta.id, "thumbnail")
                    ?: throw FileNotFoundException("Remote thumbnail unavailable")
                thumbFile.writeBytes(bytes)
            }
            val pfd = ParcelFileDescriptor.open(thumbFile, ParcelFileDescriptor.MODE_READ_ONLY)
            return AssetFileDescriptor(pfd, 0, AssetFileDescriptor.UNKNOWN_LENGTH)
        }

        throw FileNotFoundException("No thumbnail for $documentId")
    }

    override fun openDocument(
        documentId: String,
        mode: String,
        signal: CancellationSignal?
    ): ParcelFileDescriptor {
        if (mode.contains('w')) {
            throw FileNotFoundException("Immich Media Picker is read-only")
        }
        val app = appOrNull() ?: throw FileNotFoundException("App not initialized")
        val ctx = context ?: throw FileNotFoundException("No context")

        if (documentId.startsWith(PREFIX_LOCAL)) {
            val meta = decodeAssetDocId(documentId.removePrefix(PREFIX_LOCAL))
            val localUri = Uri.parse(meta.id)
            return ctx.contentResolver.openFileDescriptor(localUri, "r", signal)
                ?: throw FileNotFoundException("Unable to open local file")
        }

        if (documentId.startsWith(PREFIX_REMOTE)) {
            val meta = decodeAssetDocId(documentId.removePrefix(PREFIX_REMOTE))
            val file = runBlocking {
                app.repository.downloadRemoteFileToCache(meta.id, meta.displayName)
            }
            return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        }

        throw FileNotFoundException("Unknown documentId: $documentId")
    }

    override fun isChildDocument(parentDocumentId: String?, documentId: String?): Boolean {
        if (parentDocumentId == null || documentId == null) return false
        return parentDocumentId == DOC_ROOT ||
            documentId.startsWith(PREFIX_REMOTE) ||
            documentId.startsWith(PREFIX_LOCAL)
    }

    private fun addDirectoryRow(cursor: MatrixCursor, docId: String, displayName: String) {
        cursor.newRow().apply {
            add(Document.COLUMN_DOCUMENT_ID, docId)
            add(Document.COLUMN_DISPLAY_NAME, displayName)
            add(Document.COLUMN_MIME_TYPE, Document.MIME_TYPE_DIR)
            add(Document.COLUMN_FLAGS, 0)
            add(Document.COLUMN_SIZE, null)
            add(Document.COLUMN_LAST_MODIFIED, null)
        }
    }

    private fun addMediaItemRow(cursor: MatrixCursor, item: MediaItem) {
        val docId = if (item.localUri != null && (item.source == MediaSource.LOCAL || item.source == MediaSource.SYNCED)) {
            PREFIX_LOCAL + encodeAssetMeta(
                AssetDocMeta(
                    id = item.localUri.toString(),
                    displayName = item.displayName,
                    mimeType = item.mimeType,
                    sizeBytes = item.sizeBytes,
                    timestampMs = item.timestampMs
                )
            )
        } else {
            val rid = item.remoteId ?: return
            PREFIX_REMOTE + encodeAssetMeta(
                AssetDocMeta(
                    id = rid,
                    displayName = item.displayName,
                    mimeType = item.mimeType,
                    sizeBytes = item.sizeBytes,
                    timestampMs = item.timestampMs
                )
            )
        }
        addFileRow(cursor, docId, item.displayName, item.mimeType, item.sizeBytes, item.timestampMs)
    }

    private fun addFileRow(
        cursor: MatrixCursor,
        docId: String,
        displayName: String,
        mimeType: String,
        sizeBytes: Long,
        timestampMs: Long
    ) {
        cursor.newRow().apply {
            add(Document.COLUMN_DOCUMENT_ID, docId)
            add(Document.COLUMN_DISPLAY_NAME, displayName)
            add(Document.COLUMN_MIME_TYPE, mimeType)
            add(Document.COLUMN_FLAGS, Document.FLAG_SUPPORTS_THUMBNAIL)
            add(Document.COLUMN_SIZE, if (sizeBytes > 0L) sizeBytes else null)
            add(Document.COLUMN_LAST_MODIFIED, if (timestampMs > 0L) timestampMs else null)
        }
    }

    private data class AssetDocMeta(
        val id: String,
        val displayName: String,
        val mimeType: String,
        val sizeBytes: Long,
        val timestampMs: Long
    )

    private fun encodePair(id: String, label: String): String {
        val raw = "$id\u001F$label"
        return Base64.encodeToString(raw.toByteArray(Charsets.UTF_8), Base64.URL_SAFE or Base64.NO_WRAP)
    }

    private fun decodeSuffix(encoded: String): Pair<String, String> {
        val decoded = String(Base64.decode(encoded, Base64.URL_SAFE), Charsets.UTF_8)
        val parts = decoded.split("\u001F")
        return (parts.getOrNull(0) ?: "") to (parts.getOrNull(1) ?: "")
    }

    private fun encodeAssetMeta(meta: AssetDocMeta): String {
        val raw = listOf(
            meta.id,
            meta.displayName,
            meta.mimeType,
            meta.sizeBytes.toString(),
            meta.timestampMs.toString()
        ).joinToString("\u001F")
        return Base64.encodeToString(raw.toByteArray(Charsets.UTF_8), Base64.URL_SAFE or Base64.NO_WRAP)
    }

    private fun decodeAssetDocId(encoded: String): AssetDocMeta {
        val decoded = String(Base64.decode(encoded, Base64.URL_SAFE), Charsets.UTF_8)
        val p = decoded.split("\u001F")
        return AssetDocMeta(
            id = p.getOrNull(0).orEmpty(),
            displayName = p.getOrNull(1).orEmpty().ifBlank { "media.jpg" },
            mimeType = p.getOrNull(2).orEmpty().ifBlank { "image/jpeg" },
            sizeBytes = p.getOrNull(3)?.toLongOrNull() ?: 0L,
            timestampMs = p.getOrNull(4)?.toLongOrNull() ?: 0L
        )
    }

    companion object {
        private const val ROOT_ID = "immich_unified_root"
        private const val DOC_ROOT = "dir:root"
        private const val DOC_ALL = "dir:all"
        private const val DOC_FAVORITES = "dir:favorites"
        private const val DOC_ALBUMS = "dir:albums"
        private const val DOC_PEOPLE = "dir:people"
        private const val DOC_LOCAL = "dir:local"
        private const val PREFIX_ALBUM = "dir:album:"
        private const val PREFIX_PERSON = "dir:person:"
        private const val PREFIX_BUCKET = "dir:bucket:"
        private const val PREFIX_REMOTE = "asset:remote:"
        private const val PREFIX_LOCAL = "asset:local:"
    }
}
