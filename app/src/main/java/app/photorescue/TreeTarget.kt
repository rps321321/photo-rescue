package app.photorescue

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import app.photorescue.core.CopyTarget
import app.photorescue.core.Library
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/** A "PhotoRescue" folder inside a location the user picked on an SD card or USB drive. */
class TreeTarget(private val resolver: ContentResolver, private val tree: Uri) : CopyTarget {
    private val listings = mutableMapOf<String, MutableMap<String, String>>() // folder document id -> name -> document id

    override fun hash(path: String): String? {
        val (dirs, name) = split(path)
        val folder = folder(dirs, create = false) ?: return null
        val id = children(folder)[name] ?: return null
        return resolver.openInputStream(uri(id))?.use { Library.sha256(it) }
    }

    override fun write(path: String, source: File) {
        val (dirs, name) = split(path)
        val folder = folder(dirs, create = true)!!
        val id = children(folder)[name] ?: create(folder, name, "application/octet-stream")
        val descriptor = resolver.openFileDescriptor(uri(id), "rwt") ?: throw IOException("Cannot write $name")
        descriptor.use { fd ->
            FileOutputStream(fd.fileDescriptor).use { out ->
                source.inputStream().use { it.copyTo(out, 1 shl 16) }
                out.flush()
                out.fd.sync()
            }
        }
    }

    private fun split(path: String) = path.split('/').let { (listOf("PhotoRescue") + it.dropLast(1)) to it.last() }

    private fun folder(names: List<String>, create: Boolean): String? {
        var id = DocumentsContract.getTreeDocumentId(tree)
        for (name in names) {
            id = children(id)[name] ?: if (create) create(id, name, Document.MIME_TYPE_DIR) else return null
        }
        return id
    }

    private fun children(folder: String) = listings.getOrPut(folder) {
        val found = mutableMapOf<String, String>()
        val query = DocumentsContract.buildChildDocumentsUriUsingTree(tree, folder)
        val cursor = resolver.query(query, arrayOf(Document.COLUMN_DISPLAY_NAME, Document.COLUMN_DOCUMENT_ID), null, null, null)
            ?: throw IOException("Cannot read the chosen folder")
        cursor.use { while (it.moveToNext()) found[it.getString(0)] = it.getString(1) }
        found
    }

    private fun create(folder: String, name: String, mime: String): String {
        val made = DocumentsContract.createDocument(resolver, uri(folder), mime, name) ?: throw IOException("Cannot create $name")
        val id = DocumentsContract.getDocumentId(made)
        children(folder)[name] = id
        return id
    }

    private fun uri(id: String) = DocumentsContract.buildDocumentUriUsingTree(tree, id)
}
