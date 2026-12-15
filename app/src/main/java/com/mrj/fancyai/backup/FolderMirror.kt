package com.mrj.fancyai.backup

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import com.mrj.fancyai.util.AppLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Copies downloaded models, LoRAs, model components and gallery media to a user-chosen folder
 * (for example on an SD card) and back. These are too large for the zip backup.
 *
 * Copies are incremental: a file whose copy already exists with the same size is skipped.
 */
internal object FolderMirror {
    private const val TAG = "FolderMirror"
    const val BACKUP_FOLDER = "FancyAIModels"
    private val fixedRoots = listOf("sd_models", "loras", "models", "upscalers", "media")
    private const val COMPONENT_SUFFIX = "_components"

    data class Result(val copied: Int, val skipped: Int)

    private data class Child(val id: String, val name: String, val directory: Boolean, val size: Long)

    private fun allowedRoot(name: String) = name in fixedRoots ||
        (name.endsWith(COMPONENT_SUFFIX) && name.length > COMPONENT_SUFFIX.length && safeName(name))

    private fun safeName(name: String) = name.isNotEmpty() && !name.startsWith('.') &&
        '/' !in name && '\\' !in name && '\u0000' !in name

    /** Folders under the app's files directory that the mirror copies. */
    fun localRoots(context: Context): List<File> {
        val files = context.filesDir
        val components = files.listFiles().orEmpty().filter { it.isDirectory && allowedRoot(it.name) && it.name !in fixedRoots }
        return (fixedRoots.map { File(files, it) } + components).filter(File::isDirectory)
    }

    /** Copies every local root into `<tree>/FancyAIModels/`. */
    suspend fun backup(context: Context, tree: Uri, onProgress: (Int) -> Unit): Result = withContext(Dispatchers.IO) {
        val resolver = Resolver(context, tree)
        val base = resolver.ensureDirectory(resolver.root(), BACKUP_FOLDER)
        var copied = 0
        var skipped = 0
        suspend fun copyUp(source: File, destination: String) {
            val existing = resolver.children(destination).associateBy(Child::name)
            for (file in source.listFiles().orEmpty().sortedBy(File::getName)) {
                currentCoroutineContext().ensureActive()
                if (!safeName(file.name)) continue
                if (file.isDirectory) {
                    val child = existing[file.name]?.takeIf(Child::directory)?.id
                        ?: resolver.createDirectory(destination, file.name)
                    copyUp(file, child)
                } else if (file.isFile) {
                    val current = existing[file.name]
                    if (current != null && !current.directory && current.size == file.length()) {
                        skipped++
                        continue
                    }
                    val target = current?.takeUnless(Child::directory)?.id
                        ?: resolver.createFile(destination, file.name)
                    resolver.write(target) { output -> file.inputStream().use { it.copyTo(output) } }
                    copied++
                    onProgress(copied)
                }
            }
        }
        for (root in localRoots(context)) {
            copyUp(root, resolver.ensureDirectory(base, root.name))
        }
        AppLog.write(android.util.Log.INFO, TAG, "Folder backup copied=$copied skipped=$skipped")
        Result(copied, skipped)
    }

    /** Copies `<tree>/FancyAIModels/` back into the app. Returns null when no backup is there. */
    suspend fun restore(context: Context, tree: Uri, onProgress: (Int) -> Unit): Result? = withContext(Dispatchers.IO) {
        val resolver = Resolver(context, tree)
        val base = resolver.children(resolver.root())
            .firstOrNull { it.directory && it.name == BACKUP_FOLDER } ?: return@withContext null
        val files = context.filesDir
        var copied = 0
        var skipped = 0
        suspend fun copyDown(source: String, destination: File) {
            destination.mkdirs()
            for (child in resolver.children(source).sortedBy(Child::name)) {
                currentCoroutineContext().ensureActive()
                if (!safeName(child.name)) continue
                val target = File(destination, child.name)
                if (child.directory) {
                    copyDown(child.id, target)
                } else if (target.isFile && target.length() == child.size) {
                    skipped++
                } else {
                    val partial = File(destination, ".${child.name}.part")
                    try {
                        resolver.read(child.id) { input -> partial.outputStream().use { input.copyTo(it) } }
                        target.delete()
                        check(partial.renameTo(target)) { "Could not place ${target.name}" }
                    } finally {
                        partial.delete()
                    }
                    copied++
                    onProgress(copied)
                }
            }
        }
        for (root in resolver.children(base.id)) {
            if (root.directory && allowedRoot(root.name)) copyDown(root.id, File(files, root.name))
        }
        AppLog.write(android.util.Log.INFO, TAG, "Folder restore copied=$copied skipped=$skipped")
        Result(copied, skipped)
    }

    private class Resolver(context: Context, private val tree: Uri) {
        private val resolver = context.contentResolver

        fun root(): String = DocumentsContract.getTreeDocumentId(tree)

        fun children(parentId: String): List<Child> {
            val uri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parentId)
            val columns = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE, Document.COLUMN_SIZE)
            return resolver.query(uri, columns, null, null, null)?.use { cursor ->
                buildList {
                    while (cursor.moveToNext()) {
                        add(
                            Child(
                                id = cursor.getString(0),
                                name = cursor.getString(1).orEmpty(),
                                directory = cursor.getString(2) == Document.MIME_TYPE_DIR,
                                size = if (cursor.isNull(3)) -1L else cursor.getLong(3),
                            ),
                        )
                    }
                }
            }.orEmpty()
        }

        fun ensureDirectory(parentId: String, name: String): String =
            children(parentId).firstOrNull { it.directory && it.name == name }?.id ?: createDirectory(parentId, name)

        fun createDirectory(parentId: String, name: String): String = create(parentId, Document.MIME_TYPE_DIR, name)

        fun createFile(parentId: String, name: String): String = create(parentId, "application/octet-stream", name)

        private fun create(parentId: String, mime: String, name: String): String {
            val parent = DocumentsContract.buildDocumentUriUsingTree(tree, parentId)
            val created = checkNotNull(DocumentsContract.createDocument(resolver, parent, mime, name)) { "Could not create $name" }
            return DocumentsContract.getDocumentId(created)
        }

        fun write(documentId: String, block: (java.io.OutputStream) -> Unit) {
            val uri = DocumentsContract.buildDocumentUriUsingTree(tree, documentId)
            checkNotNull(resolver.openOutputStream(uri, "wt")) { "Could not write $documentId" }.use(block)
        }

        fun read(documentId: String, block: (java.io.InputStream) -> Unit) {
            val uri = DocumentsContract.buildDocumentUriUsingTree(tree, documentId)
            checkNotNull(resolver.openInputStream(uri)) { "Could not read $documentId" }.use(block)
        }
    }
}
