package com.changyow.mediadler.ui.post

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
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
import androidx.compose.runtime.getValue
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
import com.changyow.mediadler.data.post.articleText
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

private data class PassageMatch(val item: Int, val source: String, val searchable: String, val start: Int) {
    val text get() = if (source.length == searchable.length) source else searchable
}

private fun PostMarkdownDocument.findPassage(terms: List<String>, header: Int, hasHeader: Boolean): PassageMatch? {
    for (term in terms) {
        fun match(item: Int, source: String, visible: String = source): PassageMatch? {
            val start = visible.indexOf(term, ignoreCase = true)
            return if (start < 0) null else PassageMatch(item, source, visible, start)
        }
        var item = header + if (hasHeader) 1 else 0
        if (entries.isEmpty()) {
            match(header, text)?.let { return it }
            for ((index, section) in sections.withIndex()) {
                if (section !is PostMarkdownSection.Paragraph) continue
                val source = section.text
                val visible = source.articleText(preserveOffsets = true)
                if (visible.length == source.length) match(item + index, source, visible)?.let { return it }
                if (visible != source) match(item + index, source, source.articleText())?.let { return it }
            }
        } else {
            for (entry in entries) {
                match(item, entry.text)?.let { return it }
                item += 1 + entry.mediaCount + if (entry.articleTitle != null) 1 else 0
            }
        }
        if (note != null) match(header, note)?.let { return it }
    }
    return null
}

@Composable
internal fun PostMarkdownView(
    document: PostMarkdownDocument,
    onOpenArticle: (Int) -> Unit,
    initialSection: Int,
    startMs: Int,
    terms: List<String>,
) {
    val threaded = document.entries.isNotEmpty()
    val hasHeader = !threaded || document.category != null || document.note != null || document.mediaWarning != null
    val match = remember(document, terms) {
        val header = (if (document.labels.shortTitle != null) 1 else 0) + (if (document.labels.tags.isNotEmpty()) 1 else 0)
        document.findPassage(terms, header, hasHeader)
    }
    val list = rememberLazyListState(initialFirstVisibleItemIndex = match?.item ?: 0)
    var positioned by rememberSaveable { mutableStateOf(false) }
    var viewport by remember { mutableStateOf<LayoutCoordinates?>(null) }
    val renderText: @Composable (String, TextStyle) -> Unit = { source, style ->
        if (match == null || source != match.source) {
            Text(source, style = style)
        } else {
            HighlightedPassage(match, terms, style) { text, line ->
                val container = viewport
                if (!positioned && container != null) {
                    val y = container.localPositionOf(text, Offset.Zero).y + line
                    val distance = (y - container.size.height / 3f).roundToInt()
                    if (distance > 0) {
                        list.requestScrollToItem(list.firstVisibleItemIndex, list.firstVisibleItemScrollOffset + distance)
                    }
                    positioned = true
                }
            }
        }
    }
    var previewIndex by rememberSaveable(document.sections) { mutableStateOf(initialSection.takeIf { it >= 0 }) }
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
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
            if (hasHeader) item {
                SelectionContainer {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        if (!threaded && document.text.isNotBlank()) renderText(document.text, MaterialTheme.typography.bodyLarge)
                        document.category?.let { Text(it, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary) }
                        document.note?.let { note ->
                            Surface(color = MaterialTheme.colorScheme.secondaryContainer, shape = MaterialTheme.shapes.medium) {
                                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Text("我的備註", style = MaterialTheme.typography.labelLarge)
                                    renderText(note, LocalTextStyle.current)
                                }
                            }
                        }
                        if (!threaded) document.author?.let { Text("作者：$it", style = MaterialTheme.typography.bodyMedium) }
                    }
                }
                if (!threaded) {
                    document.articleTitle?.let { title ->
                        TextButton(onClick = { onOpenArticle(1) }) { Text("X 文章：$title") }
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
                    ThreadEntry(entry, postEntryLabel(index), entry.replyTo?.let { labels[it] ?: it }, renderText)
                }
                val start = offset
                items(entry.mediaCount) { position ->
                    val indexInDocument = start + position
                    DocumentSection(document, indexInDocument, renderText) { previewIndex = indexInDocument }
                }
                offset += entry.mediaCount
                entry.articleTitle?.let { title ->
                    val number = ++articles
                    item { TextButton(onClick = { onOpenArticle(number) }) { Text("X 文章：$title") } }
                }
            }
            if (document.threadInterrupted) item {
                Text(interruptionLabel(document.entries.size), color = MaterialTheme.colorScheme.error)
            }
            if (!threaded) items(document.sections.size) { index ->
                DocumentSection(document, index, renderText) { previewIndex = index }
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
    match: PassageMatch,
    terms: List<String>,
    style: TextStyle,
    onPositioned: (LayoutCoordinates, Float) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val highlighted = remember(match, terms, colors) {
        buildAnnotatedString {
            append(match.text)
            val mark = SpanStyle(color = colors.onTertiaryContainer, background = colors.tertiaryContainer)
            for (term in terms) {
                var start = match.searchable.indexOf(term, ignoreCase = true)
                while (start >= 0) {
                    addStyle(mark, start, start + term.length)
                    start = match.searchable.indexOf(term, start + term.length, ignoreCase = true)
                }
            }
        }
    }
    var lineTop by remember { mutableStateOf<Float?>(null) }
    Text(
        highlighted,
        style = style,
        onTextLayout = { lineTop = it.getLineTop(it.getLineForOffset(match.start)) },
        modifier = Modifier.onGloballyPositioned { text -> lineTop?.let { onPositioned(text, it) } },
    )
}

@Composable
private fun ThreadEntry(
    entry: PostArchiveEntry,
    label: String,
    parent: String?,
    renderText: @Composable (String, TextStyle) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            if (parent == null) label else "$label · 回覆$parent",
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.primary,
        )
        PostContent(entry.author, entry.publishedAt, entry.sourceUrl, entry.text, renderText)
        entry.quote?.let { quote ->
            Surface(shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceContainerHigh) {
                Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("引用", style = MaterialTheme.typography.labelLarge)
                    PostContent(quote.author, quote.publishedAt, quote.sourceUrl, quote.text)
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
    text: String,
    renderText: @Composable (String, TextStyle) -> Unit = { value, style -> Text(value, style = style) },
) {
    author?.let { Text(it, style = MaterialTheme.typography.titleMedium) }
    publishedAt?.let { Text(it.postDateLabel(), style = MaterialTheme.typography.bodySmall) }
    source?.let { SourceLink(it, it) }
    if (text.isNotBlank()) SelectionContainer { renderText(text, MaterialTheme.typography.bodyLarge) }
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
    renderText: @Composable (String, TextStyle) -> Unit,
    preview: () -> Unit,
) {
    when (val section = document.sections[index]) {
        is PostMarkdownSection.Paragraph -> if (section.articleSource == null) SelectionContainer {
            renderText(section.text, MaterialTheme.typography.bodyLarge)
        } else {
            renderText(section.text, MaterialTheme.typography.titleLarge)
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
