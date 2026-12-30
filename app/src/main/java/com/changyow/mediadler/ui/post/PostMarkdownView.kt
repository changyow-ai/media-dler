package com.changyow.mediadler.ui.post

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.PlayCircleOutline
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil.compose.AsyncImage
import com.changyow.mediadler.appContainer
import com.changyow.mediadler.data.post.PostArchiveEntry
import com.changyow.mediadler.data.post.PostLabels
import com.changyow.mediadler.data.post.PostMarkdownAttachment
import com.changyow.mediadler.data.post.PostMarkdownDocument
import com.changyow.mediadler.data.post.PostMarkdownSection
import com.changyow.mediadler.data.post.PostMetadata
import com.changyow.mediadler.data.post.editedPostLabels
import com.changyow.mediadler.data.post.interruptionLabel
import com.changyow.mediadler.data.post.isWebLink
import com.changyow.mediadler.data.post.metadata
import com.changyow.mediadler.data.post.postDateLabel
import com.changyow.mediadler.data.post.postEntryLabel
import com.changyow.mediadler.ui.common.MediaPreviewDialog
import com.changyow.mediadler.ui.transcribe.VideoTranscriptButton
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

private val metadataSaver = Saver<PostMetadata, String>(
    save = { Json.encodeToString(it) },
    restore = { Json.decodeFromString<PostMetadata>(it) },
)

@Composable
internal fun EditPostButton(
    document: PostMarkdownDocument,
    suggest: suspend (PostLabels) -> PostLabels,
    save: suspend (metadata: PostMetadata, original: PostMetadata) -> Unit,
) {
    var editing by rememberSaveable { mutableStateOf(false) }
    IconButton(onClick = { editing = true }) {
        Icon(Icons.Outlined.Edit, contentDescription = "編輯備註與分類")
    }
    if (!editing) return
    val scope = rememberCoroutineScope()
    val initial = rememberSaveable(saver = metadataSaver) { document.metadata }
    var noteDraft by rememberSaveable { mutableStateOf<String?>(null) }
    var categoryDraft by rememberSaveable { mutableStateOf<String?>(null) }
    val note = noteDraft ?: initial.note.orEmpty()
    val category = categoryDraft ?: initial.category.orEmpty()
    val original = initial.labels
    var title by rememberSaveable { mutableStateOf(original.shortTitle.orEmpty()) }
    var tags by rememberSaveable { mutableStateOf(original.tags.joinToString("、")) }
    var suggestedTitle by rememberSaveable { mutableStateOf<String?>(null) }
    var suggestedTags by rememberSaveable { mutableStateOf<ArrayList<String>?>(null) }
    var confirming by rememberSaveable { mutableStateOf(false) }
    var generating by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val enabled = !saving && !generating
    val changed = note.trim() != initial.note.orEmpty() || category.trim() != initial.category.orEmpty() ||
        title != original.shortTitle.orEmpty() || tags != original.tags.joinToString("、") ||
        suggestedTitle != null || suggestedTags != null
    AlertDialog(
        onDismissRequest = { if (!saving) editing = false },
        title = { Text("編輯收藏") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Column(
                    Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    OutlinedTextField(
                        note, { noteDraft = it }, label = { Text("我的備註") }, modifier = Modifier.fillMaxWidth(),
                        minLines = 3, maxLines = 6, enabled = enabled,
                    )
                    OutlinedTextField(
                        category, { categoryDraft = it }, label = { Text("分類") }, modifier = Modifier.fillMaxWidth(),
                        singleLine = true, enabled = enabled,
                    )
                    OutlinedTextField(
                        title, { title = it; error = null }, label = { Text("短標題（最多 15 字）") },
                        modifier = Modifier.fillMaxWidth(), singleLine = true, enabled = enabled,
                    )
                    OutlinedTextField(
                        tags, { tags = it; error = null }, label = { Text("繁中標籤（2～5 個，逗號分隔）") },
                        modifier = Modifier.fillMaxWidth(), enabled = enabled,
                    )
                }
                if (title.isBlank() || tags.isBlank()) {
                    OutlinedButton(onClick = { confirming = true }, enabled = enabled) {
                        Text(if (generating) "產生中…" else "自動補標")
                    }
                }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            TextButton(
                enabled = enabled && changed,
                onClick = {
                    val baseline = original.copy(
                        shortTitle = suggestedTitle ?: original.shortTitle,
                        tags = suggestedTags ?: original.tags,
                        titleEdited = suggestedTitle == null && original.titleEdited,
                        tagsEdited = suggestedTags == null && original.tagsEdited,
                    )
                    val draftTitle = title
                    val draftTags = tags
                    saving = true
                    error = null
                    scope.launch {
                        try {
                            val labels = try {
                                withContext(Dispatchers.Default) { editedPostLabels(baseline, draftTitle, draftTags) }
                            } catch (invalid: IllegalArgumentException) {
                                error = invalid.message
                                return@launch
                            }
                            save(PostMetadata(note.trim().ifEmpty { null }, category.trim().ifEmpty { null }, labels), initial)
                            editing = false
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            error = "無法儲存，請再試一次"
                        } finally {
                            saving = false
                        }
                    }
                },
            ) { Text(if (saving) "儲存中…" else "儲存") }
        },
        dismissButton = { TextButton(onClick = { editing = false }, enabled = !saving) { Text("取消") } },
    )
    if (confirming) ConfirmLabels(title.isBlank(), tags.isBlank(), { confirming = false }) { request ->
        confirming = false
        generating = true
        error = null
        scope.launch {
            try {
                val suggestion = suggest(request)
                suggestion.shortTitle?.let {
                    suggestedTitle = it
                    title = it
                }
                if (suggestion.tags.isNotEmpty()) {
                    suggestedTags = ArrayList(suggestion.tags)
                    tags = suggestion.tags.joinToString("、")
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                error = "無法補標，請再試一次"
            } finally {
                generating = false
            }
        }
    }
}

@Composable
private fun ConfirmLabels(
    missingTitle: Boolean,
    missingTags: Boolean,
    dismiss: () -> Unit,
    confirm: (PostLabels) -> Unit,
) {
    val settings by LocalContext.current.appContainer.settingsRepository.settings.collectAsStateWithLifecycle(initialValue = null)
    val selected = settings ?: return
    val profile = selected.postProfile
    var title by rememberSaveable { mutableStateOf(missingTitle) }
    var tags by rememberSaveable { mutableStateOf(missingTags) }
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text("自動補標") },
        text = {
            if (profile == null) {
                Text("請在「設定 → API 管理 → 貼文整理」選擇 OpenAI 金鑰與文字模型。")
            } else {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text("只傳送貼文正文、引用文章文字與既有標籤名稱到 ${profile.name}，使用 ${selected.postAi.model}，可能產生費用。")
                    if (missingTitle) LabelChoice("短標題", title) { title = it }
                    if (missingTags) LabelChoice("標籤", tags) { tags = it }
                }
            }
        },
        confirmButton = {
            if (profile != null) TextButton(
                onClick = { confirm(PostLabels(titleEdited = !title, tagsEdited = !tags)) },
                enabled = title || tags,
            ) { Text("送出") }
        },
        dismissButton = { TextButton(onClick = dismiss) { Text(if (profile == null) "關閉" else "取消") } },
    )
}

@Composable
private fun LabelChoice(label: String, checked: Boolean, change: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(checked, role = Role.Checkbox, onValueChange = change),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Checkbox(checked, onCheckedChange = null)
        Text(label)
    }
}

@Composable
internal fun PostMarkdownView(
    document: PostMarkdownDocument,
    onOpenArticle: (Int) -> Unit,
    initialSection: Int,
    startMs: Int,
    terms: List<String>,
    semantic: Boolean,
    searching: Boolean,
    onCloseSearch: () -> Unit,
) {
    val mode = when {
        searching -> ReaderSearch.IN_PAGE
        semantic -> ReaderSearch.SEMANTIC
        else -> ReaderSearch.KEYWORD
    }
    val reader = remember(document, mode) { ReaderText(document, mode) }
    var query by rememberSaveable { mutableStateOf<String?>(null) }
    val keyword = query ?: if (semantic) "" else terms.singleOrNull().orEmpty()
    val matches = remember(reader, keyword, terms, query == null) {
        when {
            searching -> reader.search(listOfNotNull(keyword.trim().takeIf { it.isNotEmpty() }))
            query == null -> reader.search(terms)
            else -> emptyList()
        }
    }
    var current by rememberSaveable(keyword, searching) { mutableIntStateOf(0) }
    val active = matches.getOrNull(current)
    val highlights = remember(matches) { matches.groupBy { it.passage } }
    val list = rememberLazyListState(initialFirstVisibleItemIndex = active?.passage?.item ?: 0)
    var positioned by rememberSaveable(keyword, searching, current) { mutableStateOf(false) }
    var viewport by remember { mutableStateOf<LayoutCoordinates?>(null) }
    LaunchedEffect(active) {
        if (active != null && !positioned && list.layoutInfo.visibleItemsInfo.none { it.index == active.passage.item }) {
            list.scrollToItem(active.passage.item)
        }
    }
    val renderText: @Composable (ReaderPassage, TextStyle) -> Unit = { passage, style ->
        val hits = highlights[passage]
        if (hits == null) {
            Text(passage.display, style = style)
        } else {
            HighlightedPassage(hits, active?.takeIf { it.passage == passage }, searching, style) { text, line ->
                val container = viewport
                if (!positioned && container != null) {
                    val y = container.localPositionOf(text, Offset.Zero).y + line
                    val distance = (y - container.size.height / 3f).roundToInt()
                    if (searching || distance > 0) {
                        list.requestScrollToItem(list.firstVisibleItemIndex, list.firstVisibleItemScrollOffset + distance)
                    }
                    positioned = true
                }
            }
        }
    }
    var previewIndex by rememberSaveable(document.sections) { mutableStateOf(initialSection.takeIf { it >= 0 }) }
    Column(Modifier.fillMaxSize().imePadding(), horizontalAlignment = Alignment.CenterHorizontally) {
        if (searching) {
            val close = {
                query = ""
                onCloseSearch()
            }
            BackHandler(onBack = close)
            ReaderSearchBar(keyword, { query = it }, current, matches.size, { current = it }, close)
        }
        LazyColumn(
            modifier = Modifier.widthIn(max = 760.dp).fillMaxSize().onPlaced { viewport = it },
            state = list,
            contentPadding = PaddingValues(20.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            document.labels.shortTitle?.let { title ->
                item { SelectionContainer { Text(title, style = MaterialTheme.typography.titleLarge) } }
            }
            if (document.labels.tags.isNotEmpty()) item {
                Text(
                    document.labels.tags.joinToString("  ") { "#$it" },
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            if (reader.hasHeader) item {
                SelectionContainer {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        if (!reader.threaded && document.text.isNotBlank()) renderText(reader.body, MaterialTheme.typography.bodyLarge)
                        document.category?.let { Text(it, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary) }
                        reader.note?.let { note ->
                            Surface(color = MaterialTheme.colorScheme.secondaryContainer, shape = MaterialTheme.shapes.medium) {
                                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Text("我的備註", style = MaterialTheme.typography.labelLarge)
                                    renderText(note, LocalTextStyle.current)
                                }
                            }
                        }
                        if (!reader.threaded) document.author?.let { Text("作者：$it", style = MaterialTheme.typography.bodyMedium) }
                    }
                }
                if (!reader.threaded) {
                    reader.title?.let { title ->
                        ArticleLink(title, renderText) { onOpenArticle(1) }
                    }
                    document.sourceUrl?.takeIf(::isWebLink)?.let { SourceLink(it, "開啟原始貼文") }
                }
                document.mediaWarning?.let { warning ->
                    Text(warning, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
                }
            }
            val labels = document.entries.mapIndexed { index, entry -> entry.id to postEntryLabel(index) }.toMap()
            var offset = 0
            var articles = 0
            document.entries.forEachIndexed { index, entry ->
                item {
                    if (index > 0) HorizontalDivider(Modifier.padding(bottom = 12.dp))
                    ThreadEntry(entry, reader.entries[index], postEntryLabel(index), entry.replyTo?.let { labels[it] ?: it }, renderText)
                }
                val start = offset
                items(entry.mediaCount) { position ->
                    val indexInDocument = start + position
                    DocumentSection(document, indexInDocument, reader, renderText) { previewIndex = indexInDocument }
                }
                offset += entry.mediaCount
                reader.entries[index].title?.let { title ->
                    val number = ++articles
                    item { ArticleLink(title, renderText) { onOpenArticle(number) } }
                }
            }
            if (document.threadInterrupted) item {
                Text(interruptionLabel(document.entries.size), color = MaterialTheme.colorScheme.error)
            }
            if (!reader.threaded) items(document.sections.size) { index ->
                DocumentSection(document, index, reader, renderText) { previewIndex = index }
            }
        }
    }
    (previewIndex?.let(document.sections::getOrNull) as? PostMarkdownAttachment)?.let { attachment ->
        attachment.uri?.let { uri ->
            MediaPreviewDialog(uri, attachment.label, attachment.isVideo,
                startMs = if (previewIndex == initialSection) startMs else 0,
                onDismiss = { previewIndex = null })
        }
    }
}

@Composable
private fun HighlightedPassage(
    matches: List<ReaderMatch>,
    active: ReaderMatch?,
    searching: Boolean,
    style: TextStyle,
    onPositioned: (LayoutCoordinates, Float) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val highlighted = remember(matches, active, colors, searching) {
        buildAnnotatedString {
            append(matches.first().text)
            val mark = SpanStyle(color = colors.onTertiaryContainer, background = colors.tertiaryContainer)
            val selected = SpanStyle(color = colors.onPrimary, background = colors.primary)
            for (match in matches) {
                addStyle(if (searching && match == active) selected else mark, match.range.first, match.range.last + 1)
            }
        }
    }
    var layout by remember { mutableStateOf<TextLayoutResult?>(null) }
    var coordinates by remember { mutableStateOf<LayoutCoordinates?>(null) }
    Text(
        highlighted,
        style = style,
        onTextLayout = { layout = it },
        modifier = Modifier.onGloballyPositioned { coordinates = it },
    )
    LaunchedEffect(active, layout, coordinates) {
        val text = coordinates ?: return@LaunchedEffect
        val result = layout ?: return@LaunchedEffect
        if (active != null && result.layoutInput.text.text == highlighted.text) {
            onPositioned(text, result.getLineTop(result.getLineForOffset(active.range.first)))
        }
    }
}

@Composable
private fun ArticleLink(
    title: ReaderPassage,
    renderText: @Composable (ReaderPassage, TextStyle) -> Unit,
    onClick: () -> Unit,
) {
    TextButton(onClick = onClick) {
        renderText(title, LocalTextStyle.current)
    }
}

@Composable
private fun ThreadEntry(
    entry: PostArchiveEntry,
    content: ReaderText.Entry,
    label: String,
    parent: String?,
    renderText: @Composable (ReaderPassage, TextStyle) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            if (parent == null) label else "$label · 回覆$parent",
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.primary,
        )
        PostContent(entry.author, entry.publishedAt, entry.sourceUrl, content.body, renderText)
        entry.quote?.let { quote ->
            Surface(shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceContainerHigh) {
                Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("引用", style = MaterialTheme.typography.labelLarge)
                    PostContent(quote.author, quote.publishedAt, quote.sourceUrl, checkNotNull(content.quote), renderText)
                }
            }
        }
    }
}

@Composable
private fun PostContent(
    author: String?,
    publishedAt: String?,
    source: String?,
    text: ReaderPassage,
    renderText: @Composable (ReaderPassage, TextStyle) -> Unit,
) {
    author?.let { Text(it, style = MaterialTheme.typography.titleMedium) }
    publishedAt?.let { Text(it.postDateLabel(), style = MaterialTheme.typography.bodySmall) }
    source?.let { SourceLink(it, it) }
    if (text.display.isNotBlank()) SelectionContainer { renderText(text, MaterialTheme.typography.bodyLarge) }
}

@Composable
private fun SourceLink(url: String, label: String) {
    val uriHandler = LocalUriHandler.current
    var openError by remember(url) { mutableStateOf(false) }
    TextButton(onClick = { openError = runCatching { uriHandler.openUri(url) }.isFailure }) { Text(label) }
    if (openError) Text("無法開啟原始連結", color = MaterialTheme.colorScheme.error)
}

@Composable
private fun DocumentSection(
    document: PostMarkdownDocument,
    index: Int,
    reader: ReaderText,
    renderText: @Composable (ReaderPassage, TextStyle) -> Unit,
    preview: () -> Unit,
) {
    when (val section = document.sections[index]) {
        is PostMarkdownSection.Paragraph -> if (section.articleSource == null) SelectionContainer {
            renderText(reader.paragraphs.getValue(index), MaterialTheme.typography.bodyLarge)
        } else {
            renderText(reader.paragraphs.getValue(index), MaterialTheme.typography.titleLarge)
            SourceLink(section.articleSource, "開啟原始貼文")
        }
        is PostMarkdownAttachment -> {
            val uri = section.uri
            when {
                uri == null -> Text("${section.label}無法開啟", color = MaterialTheme.colorScheme.error)
                section.isVideo -> Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedButton(onClick = preview, modifier = Modifier.weight(1f)) {
                        Icon(Icons.Outlined.PlayCircleOutline, contentDescription = null)
                        Text("播放${section.label}", modifier = Modifier.padding(start = 8.dp))
                    }
                    VideoTranscriptButton(uri, section.label, document.sourceUrl, document.uniqueVideo,
                        section.fingerprint, section.publishedUri)
                }
                else -> AsyncImage(
                    model = uri,
                    contentDescription = section.label,
                    modifier = Modifier.fillMaxWidth().heightIn(max = 640.dp)
                        .clickable(onClickLabel = "放大", onClick = preview),
                    contentScale = ContentScale.Fit,
                )
            }
        }
    }
}
