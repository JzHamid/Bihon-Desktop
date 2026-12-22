// SPDX-License-Identifier: Apache-2.0
package app.bihon.android.books

import android.content.Context
import android.graphics.BitmapFactory
import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import eu.kanade.presentation.theme.TachiyomiTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.withContext
import mihon.icons.materialsymbols.MaterialSymbols
import mihon.icons.materialsymbols.automirroredrounded.ArrowBack
import mihon.icons.materialsymbols.rounded.BookmarkAdd
import mihon.icons.materialsymbols.rounded.BookmarkRemove

private fun Context.reading(id: String) = getSharedPreferences("epub-$id", Context.MODE_PRIVATE)

private val imageDispatcher = Dispatchers.IO.limitedParallelism(1)

fun epubProgress(context: Context, bookId: String): Int = context.reading(bookId).getInt("percent", 0)

fun clearEpubProgress(context: Context, bookId: String) {
    context.reading(bookId).edit().clear().apply()
}

internal data class Place(val section: Int, val block: Int = 0, val offset: Int = 0) {
    fun encode() = "$section:$block:$offset"

    companion object {
        fun decode(value: String?, count: Int): Place? {
            val parts = value?.split(':') ?: return null
            if (parts.size != 3) return null
            val section = parts[0].toIntOrNull() ?: return null
            val block = parts[1].toIntOrNull() ?: return null
            val offset = parts[2].toIntOrNull() ?: return null
            if (section !in 0 until count || block !in 0..50000 || offset !in 0..100000) return null
            return Place(section, block, offset)
        }
    }
}

class EpubReaderActivity : BooksActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val id = intent.getStringExtra("bookId").orEmpty()
        if (!id.matches(Regex("[0-9a-fA-F]{64}"))) {
            finish()
            return
        }
        enableEdgeToEdge()
        setContent {
            TachiyomiTheme {
                var publication by remember { mutableStateOf<Result<Epub>?>(null) }
                LaunchedEffect(id) {
                    publication = withContext(Dispatchers.IO) {
                        runCatching { openEpub(BookShelfStore(this@EpubReaderActivity).file(id)) }
                    }
                }
                val book = publication?.getOrNull()
                when {
                    book != null -> Reader(id, book) { finish() }
                    publication == null -> Loading()
                    else -> Scaffold { padding ->
                        Column(Modifier.padding(padding).padding(24.dp)) {
                            Text("This book could not be opened. Try importing a DRM-free EPUB again.")
                            TextButton(onClick = { finish() }) { Text("Back to Books") }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun Loading() {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
}

@Composable
private fun Reader(id: String, book: Epub, exit: () -> Unit) {
    val context = LocalContext.current
    val state = remember { context.reading(id) }
    val options = remember { context.getSharedPreferences("epub-style", Context.MODE_PRIVATE) }
    val sections = book.sections
    var destination by rememberSaveable { mutableStateOf(state.getString("place", null)) }
    val target = remember(destination) { Place.decode(destination, sections.size) ?: Place(0) }
    var marks by remember {
        mutableStateOf(
            state.getStringSet("marks", null).orEmpty()
                .mapNotNull { Place.decode(it, sections.size) }
                .sortedWith(compareBy(Place::section, Place::block)),
        )
    }
    var fontSize by remember { mutableIntStateOf(options.getInt("font", 19).coerceIn(14, 34)) }
    var leading by remember { mutableIntStateOf(options.getInt("line", 16).coerceIn(12, 22)) }
    var serif by remember { mutableStateOf(options.getBoolean("serif", true)) }
    var theme by remember { mutableIntStateOf(options.getInt("theme", 0)) }
    var sheet by rememberSaveable { mutableStateOf("") }
    var generation by rememberSaveable { mutableIntStateOf(0) }

    fun navigate(place: Place) {
        destination = place.encode()
        generation++
        sheet = ""
    }

    fun saveMarks(values: List<Place>) {
        marks = values.sortedWith(compareBy(Place::section, Place::block))
        state.edit().putStringSet("marks", marks.map { it.encode() }.toSet()).apply()
    }

    LaunchedEffect(fontSize, leading, serif, theme) {
        options.edit().putInt("font", fontSize).putInt("line", leading)
            .putBoolean("serif", serif).putInt("theme", theme).apply()
    }

    val index = target.section
    val dark = theme == 3 || (theme == 0 && isSystemInDarkTheme())
    val paper = when {
        dark -> Color.Black
        theme == 2 -> Color(0xFFF6ECD8)
        else -> Color(0xFFFDFAF7)
    }
    val ink = if (dark) Color(0xFFE2E2E2) else Color(0xFF29241E)
    key(generation) {
        val start = target
        val list = rememberLazyListState(start.block, start.offset)
        var passages by remember { mutableStateOf<List<Passage>?>(null) }
        var failed by remember { mutableStateOf(false) }
        LaunchedEffect(index) {
            val reading = withContext(Dispatchers.IO) { runCatching { book.passages(index) } }
            failed = reading.isFailure
            passages = reading.getOrNull().orEmpty()
        }
        val blocks = passages
        val block = list.firstVisibleItemIndex
        val mark = marks.find { it.section == index && it.block == block }
        if (!blocks.isNullOrEmpty()) {
            fun savePosition() {
                val position = Place(index, list.firstVisibleItemIndex, list.firstVisibleItemScrollOffset)
                val fraction = if (!list.canScrollForward) 1.0 else position.block.toDouble() / blocks.size
                val percent = ((index + fraction) * 100 / sections.size).toInt().coerceIn(0, 100)
                state.edit().putString("place", position.encode()).putInt("percent", percent).apply()
            }
            LaunchedEffect(list) {
                snapshotFlow { list.firstVisibleItemIndex to list.firstVisibleItemScrollOffset }
                    .collectLatest {
                        delay(300)
                        savePosition()
                    }
            }
            DisposableEffect(list) {
                val lifecycle = (context as? EpubReaderActivity)?.lifecycle
                val observer = LifecycleEventObserver { _, event ->
                    if (event == Lifecycle.Event.ON_PAUSE) savePosition()
                }
                lifecycle?.addObserver(observer)
                onDispose {
                    lifecycle?.removeObserver(observer)
                    savePosition()
                }
            }
        }
        Scaffold(
            topBar = {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(onClick = exit) { Icon(MaterialSymbols.AutoMirroredRounded.ArrowBack, "Back to Books") }
                    Column(Modifier.weight(1f)) {
                        Text(book.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(
                            sections[index].label,
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    TextButton(onClick = { sheet = "Appearance" }) { Text("Aa", fontSize = 19.sp) }
                    IconButton(
                        enabled = !blocks.isNullOrEmpty(),
                        onClick = {
                            if (mark != null) saveMarks(marks - mark)
                            else saveMarks(marks + Place(index, block, list.firstVisibleItemScrollOffset))
                        },
                    ) {
                        if (mark == null) Icon(MaterialSymbols.Rounded.BookmarkAdd, "Add bookmark")
                        else Icon(MaterialSymbols.Rounded.BookmarkRemove, "Remove bookmark", tint = MaterialTheme.colorScheme.primary)
                    }
                }
            },
            bottomBar = {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 6.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TextButton(enabled = index > 0, onClick = { navigate(Place(index - 1)) }) { Text("Previous") }
                    TextButton(onClick = { sheet = "Contents" }, modifier = Modifier.weight(1f)) {
                        Text("Contents · " + (index + 1) + "/" + sections.size)
                    }
                    if (index < sections.lastIndex) {
                        TextButton(onClick = { navigate(Place(index + 1)) }) { Text("Next") }
                    } else {
                        TextButton(onClick = exit) { Text("Done") }
                    }
                }
            },
            contentWindowInsets = WindowInsets(0, 0, 0, 0),
            modifier = Modifier.fillMaxSize().safeDrawingPadding(),
        ) { padding ->
            Box(Modifier.fillMaxSize().padding(padding).background(paper)) {
                when {
                    blocks == null -> Loading()
                    blocks.isEmpty() -> Text(
                        if (failed) "This section could not be read. Try the next one."
                        else "No readable text or images here. Try another section.",
                        modifier = Modifier.padding(24.dp),
                        color = ink,
                    )
                    else -> LazyColumn(
                        state = list,
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(horizontal = 22.dp, vertical = 20.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        itemsIndexed(blocks) { _, passage ->
                            if (passage.image != null) {
                                Illustration(book, passage.image, passage.text, ink)
                            } else {
                                val size = if (passage.heading) fontSize + 6 else fontSize
                                Text(
                                    passage.text,
                                    color = ink,
                                    fontSize = size.sp,
                                    lineHeight = (size * leading / 10f).sp,
                                    fontFamily = if (serif) FontFamily.Serif else FontFamily.SansSerif,
                                    fontStyle = if (passage.italic) FontStyle.Italic else FontStyle.Normal,
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    if (sheet.isNotEmpty()) {
        ModalBottomSheet(onDismissRequest = { sheet = "" }) {
            val scroll = if (sheet == "Appearance") Modifier.verticalScroll(rememberScrollState()) else Modifier
            Column(Modifier.fillMaxWidth().then(scroll).padding(horizontal = 20.dp).padding(bottom = 18.dp)) {
                if (sheet == "Appearance") {
                    Text("Appearance", style = MaterialTheme.typography.titleLarge)
                    Adjustment("Text size", fontSize, 14..34) { fontSize = it }
                    Adjustment("Line spacing", leading, 12..22, leading / 10f) { leading = it }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(serif, { serif = true }, { Text("Serif", fontFamily = FontFamily.Serif) })
                        FilterChip(!serif, { serif = false }, { Text("Sans serif") })
                    }
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf("Auto", "Light", "Sepia", "Black").forEachIndexed { i, name ->
                            FilterChip(theme == i, { theme = i }, { Text(name) })
                        }
                    }
                } else {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        for (name in listOf("Contents", "Bookmarks", "Search")) {
                            FilterChip(sheet == name, { sheet = name }, { Text(name) })
                        }
                    }
                    if (sheet == "Search") {
                        SearchBook(book, ::navigate)
                    } else if (sheet == "Contents") {
                        LazyColumn(state = rememberLazyListState(index)) {
                            itemsIndexed(sections) { i, section ->
                                Text(
                                    section.label,
                                    Modifier.fillMaxWidth().clickable { navigate(Place(i)) }.padding(vertical = 16.dp),
                                    color = if (index == i) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                                )
                                HorizontalDivider()
                            }
                        }
                    } else if (marks.isEmpty()) {
                        Text("Add a bookmark while reading to save your place here.", Modifier.padding(vertical = 16.dp))
                    } else {
                        LazyColumn {
                            itemsIndexed(marks) { _, saved ->
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        sections[saved.section].label + " · Paragraph " + (saved.block + 1),
                                        Modifier.weight(1f).clickable { navigate(saved) }.padding(vertical = 14.dp),
                                    )
                                    IconButton(onClick = { saveMarks(marks - saved) }) {
                                        Icon(MaterialSymbols.Rounded.BookmarkRemove, "Remove bookmark")
                                    }
                                }
                                HorizontalDivider()
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SearchBook(book: Epub, navigate: (Place) -> Unit) {
    var text by rememberSaveable { mutableStateOf("") }
    var term by rememberSaveable { mutableStateOf("") }
    var results by remember { mutableStateOf<EpubMatches?>(null) }
    var failed by remember { mutableStateOf(false) }
    LaunchedEffect(term) {
        results = null
        failed = false
        if (term.isNotEmpty()) {
            try {
                results = withContext(Dispatchers.IO) { book.search(term) { ensureActive() } }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                failed = true
            }
        }
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        OutlinedTextField(
            value = text,
            onValueChange = {
                text = it.take(128)
                term = ""
            },
            modifier = Modifier.weight(1f),
            label = { Text("Find in book") },
            singleLine = true,
        )
        TextButton(enabled = text.isNotBlank(), onClick = { term = text.trim() }) { Text("Find") }
    }
    val matches = results
    when {
        term.isBlank() -> Unit
        failed -> Text("Couldn’t search this book.")
        matches == null -> LinearProgressIndicator(Modifier.fillMaxWidth().padding(vertical = 8.dp))
        else -> {
            val summary = when {
                matches.hits.size == 100 -> "First 100 matching paragraphs"
                matches.partial -> "Partial results. Some sections could not be searched."
                matches.hits.isEmpty() -> "No matching paragraphs"
                else -> null
            }
            if (summary != null) Text(summary, Modifier.padding(vertical = 8.dp))
            LazyColumn {
                itemsIndexed(matches.hits) { _, hit ->
                    Column(
                        Modifier.fillMaxWidth().clickable { navigate(Place(hit.section, hit.block)) }
                            .padding(vertical = 12.dp),
                    ) {
                        Text(book.sections[hit.section].label, style = MaterialTheme.typography.labelMedium)
                        Text(hit.snippet)
                    }
                    HorizontalDivider()
                }
            }
        }
    }
}

@Composable
private fun Adjustment(label: String, value: Int, range: IntRange, display: Number = value, update: (Int) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
        Text(label, Modifier.weight(1f))
        TextButton(enabled = value > range.first, onClick = { update(value - 1) }) { Text("−", fontSize = 20.sp) }
        Text(display.toString())
        TextButton(enabled = value < range.last, onClick = { update(value + 1) }) { Text("+", fontSize = 20.sp) }
    }
}

@Composable
private fun Illustration(book: Epub, image: String, label: String, ink: Color) {
    var bitmap by remember(image) { mutableStateOf<androidx.compose.ui.graphics.ImageBitmap?>(null) }
    var failed by remember(image) { mutableStateOf(false) }
    LaunchedEffect(image) {
        bitmap = withContext(imageDispatcher) {
            runCatching {
                val bytes = book.imageBytes(image)
                val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
                require(options.outWidth in 1..32768 && options.outHeight in 1..32768)
                options.inJustDecodeBounds = false
                options.inSampleSize = 1
                while (maxOf(options.outWidth, options.outHeight) / options.inSampleSize > 1800) {
                    options.inSampleSize *= 2
                }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)?.asImageBitmap()
            }.getOrNull()
        }
        failed = bitmap == null
    }
    val current = bitmap
    when {
        current != null -> Image(current, label.ifBlank { "Book illustration" }, Modifier.fillMaxWidth().heightIn(max = 800.dp))
        failed -> Text(label.ifBlank { "Image unavailable" }, color = ink)
        else -> Box(Modifier.fillMaxWidth().heightIn(min = 160.dp))
    }
}
