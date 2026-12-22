// SPDX-License-Identifier: Apache-2.0
package app.bihon.android.books

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import eu.kanade.presentation.components.AppBar
import eu.kanade.presentation.theme.TachiyomiTheme
import eu.kanade.tachiyomi.ui.base.activity.BaseActivity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import mihon.icons.materialsymbols.MaterialSymbols
import mihon.icons.materialsymbols.rounded.Add
import mihon.icons.materialsymbols.rounded.CollectionsBookmark
import mihon.icons.materialsymbols.rounded.MoreVert
import java.io.IOException

// Retain the same app lock and screenshot protections as the manga reader.
abstract class BooksActivity : BaseActivity() {
    init {
        registerSecureActivity(this)
    }
}

class BookShelfActivity : BooksActivity() {
    private val store by lazy { BookShelfStore(applicationContext) }
    private var books by mutableStateOf<List<ShelfBook>?>(null)
    private var busy by mutableStateOf(false)
    private var error by mutableStateOf<String?>(null)
    private var refresh: Job? = null
    private val picker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) changeShelf("Couldn’t import this EPUB. Check the file and available storage.") {
            importBook(uri)
        }
    }

    private fun importBook(uri: Uri) {
        require(uri.scheme == "content") { "Choose an EPUB in Files." }
        val displayName = contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { if (it.moveToFirst()) it.getString(0) else null }
            ?.substringBeforeLast('.') ?: ""
        val input = contentResolver.openInputStream(uri) ?: throw IOException("Cannot read book")
        input.use { store.importBook(it, displayName) }
    }

    private fun pickBook() {
        try {
            picker.launch(arrayOf("application/epub+zip", "application/zip", "application/octet-stream"))
        } catch (_: android.content.ActivityNotFoundException) {
            error = "Install a file picker to import an EPUB."
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent { TachiyomiTheme { Shelf() } }
    }

    override fun onResume() {
        super.onResume()
        reload()
    }

    private fun reload() {
        refresh?.cancel()
        refresh = lifecycleScope.launch {
            try {
                books = withContext(Dispatchers.IO) { store.list() }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                error = "Couldn’t load your books."
            }
        }
    }

    private fun changeShelf(message: String, action: () -> Unit) {
        if (busy) return
        busy = true
        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) { action() }
                reload()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = if (e is IllegalArgumentException) e.message?.take(200) ?: message else message
            } finally {
                busy = false
            }
        }
    }

    @Composable
    private fun Shelf() {
        val entries = books
        var removing by remember { mutableStateOf<ShelfBook?>(null) }
        Scaffold(
            topBar = {
                AppBar(
                    title = "Books",
                    navigateUp = { finish() },
                    actions = {
                        TextButton(
                            enabled = !busy,
                            onClick = { startActivity(Intent(this@BookShelfActivity, BookCatalogActivity::class.java)) },
                        ) { Text("Discover") }
                    },
                )
            },
            floatingActionButton = {
                if (!entries.isNullOrEmpty() && !busy) {
                    ExtendedFloatingActionButton(
                        text = { Text("Import EPUB") },
                        icon = { Icon(MaterialSymbols.Rounded.Add, null) },
                        onClick = ::pickBook,
                    )
                }
            },
        ) { padding ->
            Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) {
                when {
                    entries == null -> CircularProgressIndicator()
                    entries.isEmpty() -> Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(16.dp),
                    ) {
                        Icon(MaterialSymbols.Rounded.CollectionsBookmark, null, tint = MaterialTheme.colorScheme.primary)
                        Text("Your bookshelf is empty", style = MaterialTheme.typography.titleLarge)
                        Button(enabled = !busy, onClick = ::pickBook) { Text("Import EPUB") }
                    }
                    else -> LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 108.dp)) {
                        items(entries, key = { it.id }) { book ->
                            ShelfRow(book, onRemove = { removing = book })
                        }
                    }
                }
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth().align(Alignment.TopCenter))
            }
        }

        removing?.let { book ->
            AlertDialog(
                onDismissRequest = { removing = null },
                title = { Text("Remove book?") },
                text = { Text("This removes “${book.title}”, its bookmarks and progress from Bihon. Your original file stays in place.") },
                confirmButton = {
                    TextButton(onClick = {
                        removing = null
                        changeShelf("Couldn’t remove this book.") { store.remove(book.id) }
                    }) { Text("Remove", color = MaterialTheme.colorScheme.error) }
                },
                dismissButton = { TextButton(onClick = { removing = null }) { Text("Cancel") } },
            )
        }
        error?.let { message ->
            val close = { error = null; if (entries == null) finish() }
            AlertDialog(
                onDismissRequest = close,
                text = { Text(message) },
                confirmButton = { TextButton(onClick = close) { Text("OK") } },
            )
        }
    }

    @Composable
    private fun ShelfRow(book: ShelfBook, onRemove: () -> Unit) {
        var menu by remember { mutableStateOf(false) }
        Row(
            modifier = Modifier.fillMaxWidth().clickable(enabled = !busy) {
                startActivity(Intent(this@BookShelfActivity, EpubReaderActivity::class.java).putExtra("bookId", book.id))
            }.padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(book.title, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                val detail = listOfNotNull(
                    book.author.takeIf { it.isNotBlank() },
                    if (book.progress > 0) "${book.progress}% read" else null,
                ).joinToString("  •  ")
                if (detail.isNotEmpty()) {
                    Text(detail, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            Box {
                IconButton(enabled = !busy, onClick = { menu = true }) {
                    Icon(MaterialSymbols.Rounded.MoreVert, "Options for ${book.title}")
                }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    DropdownMenuItem(text = { Text("Remove book") }, onClick = { menu = false; onRemove() })
                }
            }
        }
    }
}
