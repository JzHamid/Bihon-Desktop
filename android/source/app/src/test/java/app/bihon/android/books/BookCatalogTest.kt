// SPDX-License-Identifier: Apache-2.0
package app.bihon.android.books

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class BookCatalogTest {
    private val base = BookCatalog.address(GUTENBERG)

    @Test
    fun gutenbergNavigationAndEditions() {
        val page = BookCatalog.parse(base, """
            <feed xmlns="http://www.w3.org/2005/Atom">
              <title>Search</title>
              <entry><title>Emma</title><content type="text">Jane Austen</content>
                <link rel="subsection" type="application/atom+xml;profile=opds-catalog" href="/ebooks/158.opds"/>
              </entry><link rel="next" href="/next"/>
            </feed>
        """.trimIndent())
        val item = page.items.single()
        assertEquals("Jane Austen", item.author)
        assertEquals("https://www.gutenberg.org/ebooks/158.opds", item.url.toString())
        assertEquals("https://www.gutenberg.org/next", page.next.toString())
        val edition = BookCatalog.parse(item.url, """
            <feed><entry><title>Emma</title>
                <link type="application/epub+zip" rel="http://opds-spec.org/acquisition" title="EPUB3" href="158.epub3.images"/>
            </entry></feed>
        """.trimIndent()).items.single()
        assertTrue(edition.download)
        assertEquals("EPUB3", edition.author)
        assertEquals("https://www.gutenberg.org/ebooks/158.epub3.images", edition.url.toString())
    }

    @Test
    fun jsonNavigationAndFreeAcquisitionOnly() {
        val page = BookCatalog.parse(base, """
            {"navigation":[{"title":"Browse","href":"/browse"}],"publications":[
                {"metadata":{"title":"Novel","author":[{"name":"Writer"}]},"links":[
                    {"href":"/book","type":"application/epub+zip","rel":["http://opds-spec.org/acquisition/open-access"]}]},
                {"metadata":{"title":"Shop"},"links":[
                    {"href":"/pay","type":"application/epub+zip","rel":"http://opds-spec.org/acquisition/buy"}]}
            ]}
        """.trimIndent())
        assertEquals(listOf("Browse", "Novel"), page.items.map { it.title })
        assertEquals("Writer", page.items.last().author)
    }

    @Test
    fun rejectsInsecureAndUnrelatedDocuments() {
        for (bad in listOf("file:///secret", "http://example.org", "https://u:p@example.org/")) {
            assertThrows(IllegalArgumentException::class.java) { BookCatalog.address(bad) }
        }
        assertThrows(IllegalArgumentException::class.java) { BookCatalog.parse(base, "<html/>") }
    }
}
