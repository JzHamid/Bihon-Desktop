// SPDX-License-Identifier: Apache-2.0
package app.bihon.android.books

import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode
import org.jsoup.parser.Parser
import java.io.DataInputStream
import java.io.File
import java.net.URLDecoder
import java.util.zip.ZipFile

private const val MAX_DOCUMENT_BYTES = 4 * 1024 * 1024
private const val MAX_IMAGE_BYTES = 12 * 1024 * 1024
private const val MAX_TOTAL_BYTES = 512L * 1024 * 1024
private const val MAX_CHAPTERS = 5000

internal data class Section(val path: String, val label: String)

internal data class EpubHit(val section: Int, val block: Int, val snippet: String)

internal data class EpubMatches(val hits: List<EpubHit>, val partial: Boolean)

internal data class Passage(
    val text: String,
    val heading: Boolean = false,
    val image: String? = null,
    val italic: Boolean = false,
)

internal data class Epub(
    val file: File,
    val title: String,
    val author: String,
    val sections: List<Section>,
    private val images: Set<String>,
) {
    // Each operation owns its ZipFile. No extracted files, shared streams or external requests.
    fun passages(index: Int): List<Passage> = ZipFile(file).use { it.readChapter(index) }

    // Scan one chapter at a time. No index, reading history or search terms are written to disk.
    fun search(query: String, checkActive: () -> Unit): EpubMatches = ZipFile(file).use { zip ->
        val needle = query.trim()
        require(needle.length in 1..128)
        val hits = mutableListOf<EpubHit>()
        var partial = false
        var remaining = 64L * 1024 * 1024
        for ((index, section) in sections.withIndex()) {
            checkActive()
            val entry = zip.getEntry(section.path)
            if (entry == null || entry.size !in 1..remaining) {
                partial = true
                continue
            }
            remaining -= entry.size
            val blocks = try {
                zip.readChapter(index)
            } catch (_: Exception) {
                partial = true
                continue
            }
            for ((block, passage) in blocks.withIndex()) {
                val position = passage.text.indexOf(needle, ignoreCase = true)
                if (position < 0) continue
                val start = (position - 42).coerceAtLeast(0)
                val end = (position + needle.length + 70).coerceAtMost(passage.text.length)
                val snippet = (if (start > 0) "…" else "") + passage.text.substring(start, end) +
                    (if (end < passage.text.length) "…" else "")
                hits.add(EpubHit(index, block, snippet))
                if (hits.size == 100) return@use EpubMatches(hits, partial = true)
            }
        }
        EpubMatches(hits, partial)
    }

    private fun ZipFile.readChapter(index: Int): List<Passage> {
        val path = sections[index].path
        val doc = document(path, html = true)
        doc.select("script, style, template, iframe, object, form, audio, video, [hidden]").remove()
        val result = mutableListOf<Passage>()
        val line = StringBuilder()
        var heading = false
        var italic = false
        fun flush() {
            val text = line.toString().replace(whitespace, " ").trim()
            if (text.isNotEmpty()) {
                // Short blocks keep a bookmark useful even for long unbroken paragraphs.
                for (part in text.chunked(1200)) result.add(Passage(part, heading, italic = italic))
                require(result.size <= 50000) { "Chapter too long" }
            }
            line.clear()
        }
        fun visit(node: Node, depth: Int) {
            require(depth <= 128) { "EPUB nesting too deep" }
            if (node is TextNode) {
                line.append(node.getWholeText())
                return
            }
            if (node !is Element) return
            val tag = node.normalName()
            if (tag == "img" || tag == "image") {
                flush()
                val href = node.attr("src").ifBlank { node.attr("xlink:href") }.ifBlank { node.attr("href") }
                val image = resolveResource(path, href)?.takeIf { it in images }
                val alt = node.attr("alt").take(512)
                if (image != null || alt.isNotBlank()) result.add(Passage(alt, image = image))
                require(result.size <= 50000) { "Chapter too long" }
                return
            }
            val block = node.isBlock || tag == "br"
            if (block) flush()
            val previousHeading = heading
            val previousItalic = italic
            if (tag in headings) heading = true
            if (tag == "blockquote" || tag == "cite" || tag == "figcaption") italic = true
            if (tag == "li") line.append("• ")
            for (child in node.childNodes()) visit(child, depth + 1)
            if (block) flush()
            heading = previousHeading
            italic = previousItalic
        }
        visit(doc.body(), 0)
        flush()
        return result
    }

    fun imageBytes(path: String): ByteArray {
        require(path in images)
        return ZipFile(file).use { it.boundedBytes(path, MAX_IMAGE_BYTES) }
    }
}

private val whitespace = Regex("[\\s\\u00a0]+")
private val headings = setOf("h1", "h2", "h3", "h4", "h5", "h6")
private val schemes = Regex("^[a-zA-Z][a-zA-Z0-9+.-]*:")
private val imageTypes = setOf("image/jpeg", "image/jpg", "image/png", "image/gif", "image/webp")

// Paths are archive member names, never filesystem paths. Allow ../ only inside the ZIP root.
internal fun resolveResource(base: String, reference: String): String? {
    val raw = reference.substringBefore('#').substringBefore('?')
    val path = runCatching { URLDecoder.decode(raw.replace("+", "%2B"), "UTF-8") }.getOrNull() ?: return null
    if (path.isBlank() || path.startsWith("/") || schemes.containsMatchIn(path) ||
        '\\' in path || '\u0000' in path || path.length > 2048
    ) return null
    val names = base.split('/').dropLast(1).toMutableList()
    for (part in path.split('/')) {
        when (part) {
            "." -> Unit
            ".." -> if (names.isEmpty()) return null else names.removeAt(names.lastIndex)
            "" -> return null
            else -> names.add(part)
        }
    }
    return names.joinToString("/").ifEmpty { null }
}

private fun ZipFile.boundedBytes(path: String, limit: Int): ByteArray {
    val entry = requireNotNull(getEntry(path)) { "Missing EPUB resource" }
    require(entry.size in 0L..limit.toLong()) { "Oversized EPUB resource" }
    val bytes = ByteArray(entry.size.toInt())
    DataInputStream(getInputStream(entry)).use { stream ->
        stream.readFully(bytes)
        require(stream.read() == -1) { "Oversized EPUB resource" }
    }
    return bytes
}

private fun ZipFile.document(path: String, html: Boolean = false): Document {
    val parser = if (html) Parser.htmlParser() else Parser.xmlParser()
    // Jsoup never resolves external entities or loads linked resources.
    return boundedBytes(path, MAX_DOCUMENT_BYTES).inputStream().use {
        Jsoup.parse(it, null, "", parser)
    }
}

private fun Element.named(name: String) = getAllElements().filter { it.tagName().substringAfter(':') == name }

private fun ZipFile.contents(path: String): Map<String, String> {
    val labels = mutableMapOf<String, String>()
    val doc = document(path)
    if (path.endsWith(".ncx", true) || doc.named("ncx").isNotEmpty()) {
        for (point in doc.named("navPoint")) {
            val source = point.children().firstOrNull { it.tagName().substringAfter(':') == "content" } ?: continue
            val label = point.children().firstOrNull { it.tagName().substringAfter(':') == "navLabel" } ?: continue
            val key = resolveResource(path, source.attr("src")) ?: continue
            if (key !in labels) labels[key] = label.text().take(256)
        }
    } else {
        val navs = doc.named("nav")
        val toc = navs.firstOrNull { it.attr("epub:type") == "toc" } ?: navs.firstOrNull() ?: return labels
        for (anchor in toc.named("a")) {
            val key = resolveResource(path, anchor.attr("href")) ?: continue
            if (key !in labels) labels[key] = anchor.text().take(256)
        }
    }
    return labels
}

internal fun openEpub(file: File): Epub = ZipFile(file).use { zip ->
    require(zip.size() in 1..20000) { "Invalid EPUB archive" }
    var total = 0L
    val seen = mutableSetOf<String>()
    for (entry in zip.entries().asSequence()) {
        require(entry.size in 0L..MAX_TOTAL_BYTES && seen.add(entry.name)) { "Invalid EPUB resource" }
        total += entry.size
        require(total <= MAX_TOTAL_BYTES) { "EPUB expands beyond the supported size" }
    }
    if ("META-INF/encryption.xml" in seen) {
        val methods = zip.document("META-INF/encryption.xml").named("EncryptionMethod")
        require(methods.isNotEmpty() && methods.all {
            it.attr("Algorithm") == "http://www.idpf.org/2008/embedding" ||
                it.attr("Algorithm") == "http://ns.adobe.com/pdf/enc#RC"
        }) { "Encrypted books aren't supported" }
    }
    val root = zip.document("META-INF/container.xml").named("rootfile").firstOrNull()
    val opf = requireNotNull(resolveResource("", root?.attr("full-path").orEmpty())) { "Missing EPUB package" }
    val pack = zip.document(opf)
    val title = pack.named("title").firstOrNull()?.text()?.take(256).orEmpty().ifBlank { "Untitled book" }
    val author = pack.named("creator").take(5).joinToString(", ") { it.text().take(128) }
    val items = pack.named("item")
    val paths = mutableMapOf<String, String>()
    val images = mutableSetOf<String>()
    var nav: String? = null
    var ncx: String? = null
    for (item in items) {
        val path = resolveResource(opf, item.attr("href")) ?: continue
        when (item.attr("media-type").lowercase()) {
            "application/xhtml+xml", "text/html" -> {
                paths[item.attr("id")] = path
                if ("nav" in item.attr("properties").split(' ')) nav = path
            }
            "application/x-dtbncx+xml" -> ncx = path
            in imageTypes -> images.add(path)
        }
    }
    val labels = (nav ?: ncx)?.let { runCatching { zip.contents(it) }.getOrNull() }.orEmpty()
    val refs = pack.named("itemref")
    require(refs.size in 1..MAX_CHAPTERS) { "Invalid reading order" }
    val sections = refs.mapNotNull { ref ->
        val path = paths[ref.attr("idref")] ?: return@mapNotNull null
        val item = zip.getEntry(path)
        require(item != null && item.size in 1L..MAX_DOCUMENT_BYTES.toLong()) { "Invalid EPUB chapter" }
        Section(path, labels[path].orEmpty())
    }.mapIndexed { index, section ->
        section.copy(label = section.label.ifBlank { "Section " + (index + 1) })
    }
    require(sections.isNotEmpty()) { "No readable EPUB chapters" }
    Epub(file, title, author, sections, images)
}

fun readEpubInfo(file: File): Pair<String, String> = openEpub(file).let { it.title to it.author }
