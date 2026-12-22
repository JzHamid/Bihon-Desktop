// SPDX-License-Identifier: Apache-2.0
package app.bihon.android.books

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class EpubTest {
    private fun fixture(folder: File, extra: Map<String, String> = emptyMap()): File {
        val entries = mapOf(
            "mimetype" to "application/epub+zip",
            "META-INF/container.xml" to """<container><rootfiles><rootfile full-path="OPS/package.opf"/></rootfiles></container>""",
            "OPS/package.opf" to """
                <package xmlns:dc="http://purl.org/dc/elements/1.1/">
                    <metadata><dc:title>A &amp; B</dc:title><dc:creator>Jane Doe</dc:creator></metadata>
                    <manifest>
                      <item id="nav" properties="nav" href="nav.xhtml" media-type="application/xhtml+xml"/>
                      <item id="b" href="text/b.xhtml" media-type="application/xhtml+xml"/>
                      <item id="a" href="text/a%20one.xhtml" media-type="application/xhtml+xml"/>
                      <item id="img" href="art.png" media-type="image/png"/>
                    </manifest>
                    <spine><itemref idref="a"/><itemref idref="b"/></spine>
                </package>
            """.trimIndent(),
            "OPS/nav.xhtml" to """<html><nav epub:type="toc"><a href="text/a%20one.xhtml#start">Start here</a></nav></html>""",
            "OPS/text/a one.xhtml" to """
                <html><body><h1>Intro</h1><script>throw "not a paragraph"</script>
                <p>Hello <em>there!</em></p><img src="../art.png" alt="Portrait"/>
                <img src="https://example.org/tracker.png"/><img src="file:///private"/>
                <iframe src="https://example.org/">Ignored</iframe></body></html>
            """.trimIndent(),
            "OPS/text/b.xhtml" to "<html><body><p>End</p></body></html>",
            "OPS/art.png" to "image bytes",
        ) + extra
        return File(folder, "sample.epub").also { file ->
            ZipOutputStream(file.outputStream()).use { zip ->
                for ((name, content) in entries) {
                    zip.putNextEntry(ZipEntry(name))
                    zip.write(content.toByteArray())
                    zip.closeEntry()
                }
            }
        }
    }

    @Test
    fun readsSpineAndExtractsOnlyLocalContent(@TempDir folder: File) {
        val file = fixture(folder)
        readEpubInfo(file) shouldBe ("A & B" to "Jane Doe")
        val book = openEpub(file)
        book.sections.map { it.label } shouldBe listOf("Start here", "Section 2")
        book.passages(0) shouldBe listOf(
            Passage("Intro", heading = true),
            Passage("Hello there!"),
            Passage("Portrait", image = "OPS/art.png"),
        )
        String(book.imageBytes("OPS/art.png")) shouldBe "image bytes"
        book.passages(1) shouldBe listOf(Passage("End"))
        runCatching { book.imageBytes("OPS/package.opf") }.isFailure shouldBe true
    }

    @Test
    fun findsParagraphsAndBoundsWork(@TempDir folder: File) {
        val book = openEpub(fixture(folder))
        book.search(" THERE ") {} shouldBe EpubMatches(listOf(EpubHit(0, 1, "Hello there!")), partial = false)
        book.search("End") {}.hits.single().section shouldBe 1
        book.search("script") {}.hits shouldBe emptyList<EpubHit>()
        runCatching { book.search("sample") { error("Cancelled") } }.isFailure shouldBe true
        val many = fixture(folder, mapOf("OPS/text/b.xhtml" to "<p>target</p>".repeat(500)))
        val matches = openEpub(many).search("target") {}
        matches.hits.size shouldBe 100
        matches.partial shouldBe true
    }

    @Test
    fun rejectsEncryptedAndOversizedBooks(@TempDir folder: File) {
        val file = fixture(folder, mapOf("META-INF/encryption.xml" to "<EncryptionMethod Algorithm='other'/>"))
        runCatching { openEpub(file) }.isFailure shouldBe true
        val large = fixture(folder, mapOf("OPS/text/b.xhtml" to "x".repeat(4 * 1024 * 1024 + 1)))
        runCatching { openEpub(large) }.isFailure shouldBe true
    }

    @Test
    fun pathsCannotEscapeTheArchive() {
        resolveResource("OPS/book.opf", "../images/a+b.jpg") shouldBe "images/a+b.jpg"
        for (href in listOf("//host/path", "https://host/", "file:///abc", "%2e%2e/../x", "\\ab", "/abs", "%00")) {
            resolveResource("OPS/book.opf", href) shouldBe null
        }
    }

    @Test
    fun restoresAndValidatesBookmarks() {
        val place = Place(4, 25, 126)
        Place.decode(place.encode(), 5) shouldBe place
        Place.decode("4:25:126", 4) shouldBe null
        Place.decode("0:1:-1", 4) shouldBe null
        Place.decode(null, 4) shouldBe null
    }
}
