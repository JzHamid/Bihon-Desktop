// SPDX-License-Identifier: Apache-2.0
package app.bihon.android.books

import android.os.Bundle
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import eu.kanade.presentation.theme.TachiyomiTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl

class BookCatalogActivity : BooksActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent { TachiyomiTheme { Discover() } }
    }

    @Composable
    private fun Discover() {
        val prefs = remember { getSharedPreferences("book-catalogs", MODE_PRIVATE) }
        var catalogs by remember { mutableStateOf(prefs.getStringSet("urls", null).orEmpty().sorted()) }
        var query by remember { mutableStateOf("") }
        var input by remember { mutableStateOf<String?>(null) }
        var remove by remember { mutableStateOf<String?>(null) }
        var history by remember { mutableStateOf(emptyList<CatalogPage>()) }
        var busy by remember { mutableStateOf(false) }
        var error by remember { mutableStateOf<String?>(null) }
        val page = history.lastOrNull()
        val focus = LocalFocusManager.current
        val scope = rememberCoroutineScope()
        fun back() {
            if (history.isEmpty()) finish() else history = history.dropLast(1)
            error = null
        }
        fun visit(url: HttpUrl, book: CatalogItem? = null) {
            if (busy) return
            focus.clearFocus()
            busy = true
            error = null
            scope.launch {
                try {
                    if (book == null) {
                        val result = withContext(Dispatchers.IO) { BookCatalog.load(url) }
                        history = history.takeLast(15) + result
                    } else {
                        withContext(Dispatchers.IO) {
                            BookCatalog.download(book, BookShelfStore(applicationContext))
                        }
                        Toast.makeText(applicationContext, "Saved to Books", Toast.LENGTH_SHORT).show()
                        finish()
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    error = if (book == null) "Couldn’t open this catalog. Check the address and connection."
                    else "Couldn’t save this book. Choose a DRM-free EPUB up to 128 MB."
                } finally {
                    busy = false
                }
            }
        }
        fun save(values: List<String>) {
            catalogs = values.distinct().sorted()
            prefs.edit().putStringSet("urls", catalogs.toSet()).apply()
        }
        BackHandler(enabled = page != null && !busy) { back() }
        Scaffold(topBar = {
            TopAppBar(
                title = { Text(page?.title ?: "Discover", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                navigationIcon = { TextButton(onClick = { back() }, enabled = !busy) { Text("Back") } },
            )
        }) { padding ->
            Column(Modifier.padding(padding).fillMaxSize()) {
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                error?.let { Text(it, Modifier.padding(20.dp), color = MaterialTheme.colorScheme.error) }
                key(page) {
                    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 24.dp)) {
                        if (page == null) {
                            item {
                                Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                                    Text("Project Gutenberg", style = MaterialTheme.typography.titleLarge)
                                    OutlinedTextField(
                                        value = query, onValueChange = { query = it.take(160) },
                                        label = { Text("Title or author") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                                    )
                                    Button(onClick = {
                                        val url = BookCatalog.address(GUTENBERG).newBuilder()
                                        if (query.isNotBlank()) url.addQueryParameter("query", query.trim())
                                        visit(url.build())
                                    }, enabled = !busy) { Text(if (query.isBlank()) "Browse books" else "Search") }
                                    HorizontalDivider(Modifier.padding(top = 10.dp))
                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                                        Text("Catalogs", style = MaterialTheme.typography.titleMedium)
                                        TextButton(onClick = { input = "" }, enabled = !busy) { Text("Add OPDS") }
                                    }
                                }
                            }
                            items(catalogs) { url ->
                                ListItem(
                                    headlineContent = { Text(BookCatalog.address(url).host) },
                                    supportingContent = { Text(BookCatalog.address(url).encodedPath, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                    modifier = Modifier.clickable(enabled = !busy) { visit(BookCatalog.address(url)) },
                                    trailingContent = { TextButton(onClick = { remove = url }, enabled = !busy) { Text("Remove") } },
                                )
                            }
                        } else {
                            if (page.items.isEmpty()) item { Text("No EPUBs or collections found.", Modifier.padding(20.dp)) }
                            items(page.items) { item ->
                                ListItem(
                                    headlineContent = { Text(item.title, maxLines = 3, overflow = TextOverflow.Ellipsis) },
                                    supportingContent = {
                                        Text(item.author.ifBlank { item.url.host }, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                    },
                                    trailingContent = { Text(if (item.download) "Save EPUB" else "Open", color = MaterialTheme.colorScheme.primary) },
                                    modifier = Modifier.clickable(enabled = !busy) {
                                        visit(item.url, item.takeIf { it.download })
                                    },
                                )
                            }
                            page.next?.let { next ->
                                item { TextButton(onClick = { visit(next) }, enabled = !busy, modifier = Modifier.fillMaxWidth()) { Text("Next page") } }
                            }
                        }
                    }
                }
            }
        }
        input?.let { raw ->
            val url = runCatching { BookCatalog.address(raw) }.getOrNull()
            AlertDialog(
                onDismissRequest = { input = null },
                title = { Text("Add OPDS catalog") },
                text = { OutlinedTextField(value = raw, onValueChange = { input = it.take(2000) },
                    label = { Text("Public HTTPS address") }, singleLine = true, isError = raw.isNotBlank() && url == null) },
                confirmButton = { TextButton(onClick = { save(catalogs + url.toString()); input = null }, enabled = url != null) { Text("Add") } },
                dismissButton = { TextButton(onClick = { input = null }) { Text("Cancel") } },
            )
        }
        remove?.let { url ->
            AlertDialog(
                onDismissRequest = { remove = null },
                title = { Text("Remove catalog?") },
                text = { Text("Books you saved will stay on this device.") },
                confirmButton = { TextButton(onClick = { save(catalogs - url); remove = null }) { Text("Remove") } },
                dismissButton = { TextButton(onClick = { remove = null }) { Text("Cancel") } },
            )
        }
    }
}
