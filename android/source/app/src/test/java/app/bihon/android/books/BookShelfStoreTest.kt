// SPDX-License-Identifier: Apache-2.0
package app.bihon.android.books

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.IOException
import java.io.InputStream

class BookShelfStoreTest {
    @TempDir
    lateinit var directory: File

    private val shelf get() = File(directory, "books")
    private val progress = mutableMapOf<String, Int>()

    private fun store() = BookShelfStore(
        root = shelf,
        inspect = {
            require(it.readText().startsWith("book"))
            "" to "Test author"
        },
        progress = { progress[it] ?: 0 },
        clearProgress = { progress.remove(it) },
        maxBytes = 8,
    )

    @Test
    fun `managed copies survive reopening and duplicates keep title and progress`() {
        val original = File(directory, "original.epub").apply { writeText("book1") }
        val first = original.inputStream().use { store().importBook(it, "First title") }
        first.id.length shouldBe 64
        store().file(first.id).readText() shouldBe "book1"
        progress[first.id] = 48
        val again = original.inputStream().use { store().importBook(it, "New title") }
        again shouldBe first.copy(progress = 48)
        store().list() shouldBe listOf(again)
        store().remove(first.id)
        store().list() shouldBe emptyList<ShelfBook>()
        progress.isEmpty() shouldBe true
        original.readText() shouldBe "book1"
    }

    @Test
    fun `empty unsupported oversized and interrupted imports leave no partial books`() {
        val interrupted = object : InputStream() {
            override fun read(): Int = throw IOException("Disconnected")
        }
        listOf("".byteInputStream(), "bad".byteInputStream(), "book12345".byteInputStream(), interrupted).forEach {
            runCatching { store().importBook(it, "Title") }.isFailure shouldBe true
            shelf.listFiles()!!.size shouldBe 0
        }
    }

    @Test
    fun `paths from metadata and identifiers cannot escape the shelf`() {
        val original = File(directory, "original").apply { writeText("book") }
        val book = store().importBook("book".byteInputStream(), "../original")
        store().file(book.id).canonicalFile.parentFile.parentFile shouldBe shelf.canonicalFile
        runCatching { store().remove("../original") }.isFailure shouldBe true
        original.readText() shouldBe "book"
    }
}
