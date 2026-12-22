// SPDX-License-Identifier: Apache-2.0
package app.bihon.android.books

import android.content.Context
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Properties

const val MAX_EPUB_BYTES = 128L * 1024 * 1024

data class ShelfBook(
    val id: String,
    val title: String,
    val author: String,
    val progress: Int = 0,
)

// Only a validated, complete copy and its metadata are ever visible to the shelf.
// No paths, content-provider permissions or writable handles to originals are kept.
class BookShelfStore internal constructor(
    private val root: File,
    private val inspect: (File) -> Pair<String, String>,
    private val progress: (String) -> Int,
    private val clearProgress: (String) -> Unit,
    private val maxBytes: Long = MAX_EPUB_BYTES,
) {
    constructor(context: Context) : this(
        File(context.filesDir, "books"),
        ::readEpubInfo,
        { epubProgress(context, it) },
        { clearEpubProgress(context, it) },
    )

    fun file(bookId: String): File {
        require(ID.matches(bookId)) { "Invalid book identifier" }
        return File(root, "$bookId/book.epub")
    }

    fun list(): List<ShelfBook> = synchronized(lock) {
        if (!root.exists()) return@synchronized emptyList()
        val entries = root.listFiles() ?: throw IOException("Cannot open bookshelf")
        entries.filter { ID.matches(it.name) && file(it.name).isFile }
            .sortedByDescending { it.lastModified() }
            .map { readBook(it.name) }
    }

    private fun readBook(id: String): ShelfBook {
        val metadata = Properties()
        File(root, "$id/info").inputStream().use { metadata.load(it) }
        return ShelfBook(id, metadata.getProperty("title"), metadata.getProperty("author"), progress(id))
    }

    fun importBook(input: InputStream, fallbackName: String): ShelfBook {
        if (!root.isDirectory && !root.mkdirs() && !root.isDirectory) throw IOException("Cannot create bookshelf")
        val stage = Files.createTempDirectory(root.toPath(), ".import-").toFile()
        try {
            val stagedBook = File(stage, "book.epub")
            val digest = MessageDigest.getInstance("SHA-256")
            stagedBook.outputStream().use { output ->
                val buffer = ByteArray(65536)
                var size = 0L
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    size += count
                    require(size <= maxBytes) { "Choose an EPUB of 128 MB or less." }
                    digest.update(buffer, 0, count)
                    output.write(buffer, 0, count)
                }
                require(size > 0) { "This file is empty." }
            }
            val id = digest.digest().joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
            val (title, author) = inspect(stagedBook)
            val info = Properties().apply {
                setProperty("title", title.ifBlank { fallbackName.ifBlank { "Untitled book" } }.take(300))
                setProperty("author", author.take(300))
            }
            File(stage, "info").outputStream().use { info.store(it, null) }
            return synchronized(lock) {
                if (!file(id).exists()) {
                    Files.move(stage.toPath(), File(root, id).toPath(), StandardCopyOption.ATOMIC_MOVE)
                }
                readBook(id)
            }
        } finally {
            if (stage.exists()) stage.deleteRecursively()
        }
    }

    fun remove(bookId: String) = synchronized(lock) {
        val copy = file(bookId)
        if (copy.exists() && !copy.delete()) throw IOException("Cannot remove book")
        File(root, "$bookId/info").delete()
        File(root, bookId).delete()
        clearProgress(bookId)
    }

    private companion object {
        val ID = Regex("[0-9a-f]{64}")
        val lock = Any()
    }
}
