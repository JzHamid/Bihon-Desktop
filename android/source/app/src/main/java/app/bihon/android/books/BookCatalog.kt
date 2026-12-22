// SPDX-License-Identifier: Apache-2.0
package app.bihon.android.books

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.ResponseBody
import org.jsoup.Jsoup
import org.jsoup.parser.Parser
import java.io.IOException
import java.net.Proxy
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit

internal const val GUTENBERG = "https://www.gutenberg.org/ebooks/search.opds/"
internal data class CatalogItem(val title: String, val author: String, val url: HttpUrl, val download: Boolean)
internal data class CatalogPage(val title: String, val items: List<CatalogItem>, val next: HttpUrl?)

internal object BookCatalog {
    private const val LIMIT = 4L * 1024 * 1024
    private val client by lazy {
        OkHttpClient.Builder().proxy(Proxy.NO_PROXY).followRedirects(false)
            .dns(object : Dns {
                override fun lookup(hostname: String) = Dns.SYSTEM.lookup(hostname).also { addresses ->
                    if (addresses.any {
                        it.isLoopbackAddress || it.isLinkLocalAddress || it.isAnyLocalAddress ||
                            it.isSiteLocalAddress || it.isMulticastAddress ||
                            (it.address.size == 16 && (it.address[0].toInt() and 254) == 252)
                    }) throw UnknownHostException("Use a public catalog")
                }
            })
            .callTimeout(90, TimeUnit.SECONDS).readTimeout(25, TimeUnit.SECONDS).build()
    }

    private fun allowed(url: HttpUrl) = url.isHttps && url.username.isEmpty() && url.password.isEmpty()
    fun address(text: String) = text.trim().toHttpUrl().also { require(allowed(it)) }

    private fun <T> request(start: HttpUrl, accept: String, read: (HttpUrl, ResponseBody) -> T): T {
        var url = start
        repeat(6) {
            require(allowed(url))
            val req = Request.Builder().url(url).header("Accept", accept).build()
            client.newCall(req).execute().use { response ->
                if (response.isRedirect) {
                    url = response.header("Location")?.let { url.resolve(it) } ?: throw IOException()
                } else {
                    if (!response.isSuccessful) throw IOException()
                    return read(url, response.body)
                }
            }
        }
        throw IOException("Too many redirects")
    }

    fun download(item: CatalogItem, store: BookShelfStore): ShelfBook {
        require(item.download)
        return request(item.url, "application/epub+zip, application/octet-stream") { _, body ->
            require(body.contentLength() <= MAX_EPUB_BYTES)
            body.byteStream().use { store.importBook(it, item.title) }
        }
    }

    fun load(url: HttpUrl) = request(url, "application/atom+xml, application/opds+json, application/xml, application/json") { base, body ->
        require(body.contentLength() <= LIMIT && !body.source().request(LIMIT + 1))
        parse(base, body.string().trimStart('\uFEFF', ' ', '\n', '\t', '\r'))
    }

    private data class Link(val href: String, val type: String, val rel: String)

    fun parse(base: HttpUrl, text: String): CatalogPage {
        val items = mutableListOf<CatalogItem>()
        val next: HttpUrl?
        fun absolute(s: String) = s.takeIf { it.isNotBlank() }?.let { base.resolve(it) }?.takeIf(::allowed)
        fun entry(title: String, author: String, links: List<Link>, navigation: Boolean = false) {
            val acquisition = links.firstOrNull {
                it.type.startsWith("application/epub+zip") &&
                    it.rel.split(" ").any { r -> r == "http://opds-spec.org/acquisition" || r == "http://opds-spec.org/acquisition/open-access" }
            }
            val link = acquisition ?: links.firstOrNull {
                navigation || it.type.startsWith("application/atom+xml") || it.type.startsWith("application/opds+json")
            } ?: return
            val target = absolute(link.href) ?: return
            if (target != base) items.add(CatalogItem(title.take(260).ifBlank { target.host }, author.take(150), target, acquisition != null))
        }

        val title = if (text.startsWith("{")) {
            fun JsonElement?.many() = when (this) {
                is JsonArray -> this.toList()
                null -> emptyList()
                else -> listOf(this)
            }
            fun JsonElement?.label(): String = when (this) {
                is JsonPrimitive -> content
                is JsonObject -> ((get("name") ?: values.firstOrNull()) as? JsonPrimitive)?.content.orEmpty()
                else -> ""
            }
            fun link(l: JsonObject) = Link(l["href"].label(), l["type"].label(), l["rel"].many().joinToString(" ") { it.label() })
            val doc = Json.parseToJsonElement(text) as JsonObject
            require(listOf("navigation", "publications", "groups").any { it in doc })
            for (group in listOf(doc) + doc["groups"].many().filterIsInstance<JsonObject>()) {
                for (nav in group["navigation"].many().filterIsInstance<JsonObject>()) {
                    entry(nav["title"].label(), "", listOf(link(nav)), navigation = true)
                }
                for (pub in group["publications"].many().filterIsInstance<JsonObject>()) {
                    val meta = pub["metadata"] as? JsonObject ?: continue
                    entry(meta["title"].label(), meta["author"].many().joinToString { it.label() },
                        pub["links"].many().filterIsInstance<JsonObject>().map(::link))
                }
            }
            next = doc["links"].many().filterIsInstance<JsonObject>().map(::link)
                .firstOrNull { "next" in it.rel.split(' ') }?.let { absolute(it.href) }
            (doc["metadata"] as? JsonObject)?.get("title").label()
        } else {
            val root = Jsoup.parse(text, "", Parser.xmlParser()).children().first() ?: error("Empty feed")
            fun org.jsoup.nodes.Element.nodes(tag: String) = children().toList().filter { it.tagName().substringAfter(':') == tag }
            require(root.tagName().substringAfter(':') in listOf("feed", "entry"))
            val entries = if (root.tagName().endsWith("entry")) listOf(root) else root.nodes("entry")
            for (item in entries) {
                val author = item.nodes("author").joinToString { it.nodes("name").firstOrNull()?.text().orEmpty() }
                entry(item.nodes("title").firstOrNull()?.text().orEmpty(),
                    item.nodes("link").firstOrNull { it.attr("type").startsWith("application/epub+zip") }?.attr("title").orEmpty()
                        .ifBlank { author }.ifBlank { item.nodes("content").firstOrNull { it.attr("type") == "text" }?.text().orEmpty() },
                    item.nodes("link").map { Link(it.attr("href"), it.attr("type"), it.attr("rel")) })
            }
            next = root.nodes("link").firstOrNull { it.attr("rel") == "next" }?.let { absolute(it.attr("href")) }
            root.nodes("title").firstOrNull()?.text().orEmpty()
        }
        return CatalogPage(title.take(120).ifBlank { base.host }, items.distinctBy { it.url }.take(300), next)
    }
}
