package com.changyow.mediadler.ui.picker

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.changyow.mediadler.core.model.ApiProfile
import com.changyow.mediadler.core.model.PostAiConfig
import com.changyow.mediadler.data.post.PostEntry
import com.changyow.mediadler.data.post.SocialPost
import com.changyow.mediadler.data.post.postEntryLabel
import java.io.IOException

private sealed interface TranslationRow {
    data class Source(val index: Int) : TranslationRow
    data class Picture(val number: Int, val image: TranslationImage) : TranslationRow
    data class Text(val paragraph: PostParagraph, val label: String? = null) : TranslationRow
}

@Composable
internal fun PostEntrySource(entry: PostEntry, label: String) {
    val source = entry.sourceUrl
    if (source == null) {
        Text(label, style = MaterialTheme.typography.titleSmall)
        return
    }
    val handler = LocalUriHandler.current
    var failed by remember(source) { mutableStateOf(false) }
    Row(
        modifier = Modifier.fillMaxWidth().clickable(role = Role.Button, onClickLabel = "開啟原始貼文") {
            try {
                handler.openUri(source)
            } catch (_: IllegalArgumentException) {
                failed = true
            }
        }.padding(vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, style = MaterialTheme.typography.titleSmall)
        Text(source, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
    }
    if (failed) Text("無法開啟原始連結", color = MaterialTheme.colorScheme.error)
}

@Composable
internal fun PostTranslationDialog(
    post: SocialPost,
    profile: ApiProfile,
    config: PostAiConfig,
    generate: suspend (ApiProfile, PostAiConfig, String, String) -> String,
    close: () -> Unit,
) {
    val context = LocalContext.current
    val reading = remember(post) { post.readingItems() }
    val images = remember(reading) { reading.filterIsInstance<PostReadingImage>() }
    val textCount = reading.size - images.size
    var includeImages by remember { mutableStateOf(textCount == 0) }
    val results = remember { mutableStateListOf<TranslationImage>() }
    val readingImages = includeImages && results.size < images.size
    LaunchedEffect(includeImages) {
        if (!includeImages) return@LaunchedEffect
        var firstId = textCount + 1
        for (source in images) {
            val image = context.readTranslationImage(source, firstId)
            results.add(image)
            firstId += image.paragraphs.size
        }
    }
    val rows = remember(post, results.size) {
        buildList {
            var previous: Int? = null
            var imageNumber = 0
            for (item in reading) {
                if (item is PostReadingImage && imageNumber == results.size) continue
                val index = item.entryIndex
                if (index != null && index != previous && (post.entries.size > 1 || post.threadInterrupted)) {
                    add(TranslationRow.Source(index))
                }
                previous = index
                when (item) {
                    is PostParagraph -> add(TranslationRow.Text(item))
                    is PostReadingImage -> {
                        val image = results[imageNumber++]
                        add(TranslationRow.Picture(imageNumber, image))
                        image.paragraphs.forEachIndexed { line, paragraph ->
                            add(TranslationRow.Text(paragraph, "圖片 $imageNumber · 第 ${line + 1} 框"))
                        }
                    }
                }
            }
        }
    }
    val paragraphs = remember(rows) { rows.filterIsInstance<TranslationRow.Text>().map { it.paragraph } }
    var excluded by remember { mutableStateOf(emptySet<Int>()) }
    val selected = remember(paragraphs, excluded) { paragraphs.filterNot { it.id in excluded } }
    val translated = remember { mutableStateMapOf<Int, String>() }
    var attempt by remember { mutableIntStateOf(0) }
    var error by remember(attempt) { mutableStateOf<String?>(null) }
    var compare by remember { mutableStateOf(true) }
    val list = rememberLazyListState()
    val lastSourceLine = remember { mutableMapOf<Int, Int>() }
    var originalAnchor by remember { mutableStateOf<Pair<Int, Int>?>(null) }
    var bottomPadding by remember { mutableStateOf(12.dp) }
    val density = LocalDensity.current
    LaunchedEffect(originalAnchor) {
        val (index, offset) = originalAnchor ?: return@LaunchedEffect
        withFrameNanos { }
        if (list.canScrollForward) return@LaunchedEffect
        val item = list.layoutInfo.visibleItemsInfo.firstOrNull { it.index == index } ?: return@LaunchedEffect
        val shift = item.offset + offset
        if (shift > 0) {
            bottomPadding = with(density) { 12.dp + shift.toDp() }
            list.requestScrollToItem(index, offset)
        }
    }
    val selecting = attempt == 0
    val loading = !selecting && error == null && translated.size < selected.size
    LaunchedEffect(attempt) {
        if (selecting) return@LaunchedEffect
        try {
            translatePost(selected, translated) { input, instructions -> generate(profile, config, input, instructions) }
        } catch (failure: IOException) {
            error = failure.message ?: "翻譯失敗"
        }
    }
    PickerDialog(onClose = close) {
        Column(Modifier.padding(start = 20.dp, top = 16.dp, end = 12.dp, bottom = 8.dp)) {
            PickerHeader(if (selecting) "翻譯整篇" else if (compare) "繁中對照" else "原文", onClose = close)
        }
        HorizontalDivider()
        LazyColumn(
            modifier = Modifier.weight(1f, fill = false),
            state = list,
            contentPadding = PaddingValues(start = 20.dp, top = 12.dp, end = 20.dp, bottom = bottomPadding),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            items(rows) { row ->
                if (row is TranslationRow.Source) {
                    val entry = post.entries[row.index]
                    PostEntrySource(entry, postEntryLabel(row.index))
                    return@items
                }
                if (row is TranslationRow.Picture) {
                    TranslationImageHeader(row.number, row.image)
                    return@items
                }
                val (paragraph, label) = row as TranslationRow.Text
                if (label != null) Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                val style = if (paragraph.isTitle) MaterialTheme.typography.titleMedium else MaterialTheme.typography.bodyLarge
                if (selecting) {
                    val included = paragraph.id !in excluded
                    Row(
                        Modifier.fillMaxWidth().toggleable(included, role = Role.Checkbox) {
                            excluded = if (it) excluded - paragraph.id else excluded + paragraph.id
                        }.padding(vertical = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Checkbox(included, onCheckedChange = null)
                        Text(paragraph.text, style = style)
                    }
                } else {
                    val translation = translated[paragraph.id].takeIf { compare }
                    SelectionContainer {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(
                                paragraph.text, style = style,
                                onTextLayout = { lastSourceLine[paragraph.id] = it.getLineTop(it.lineCount - 1).toInt() },
                                color = if (translation == null) MaterialTheme.colorScheme.onSurface
                                else MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            if (translation != null) Text(translation, style = style)
                        }
                    }
                }
            }
        }
        if (loading || readingImages) LinearProgressIndicator(modifier = Modifier.fillMaxWidth()) else HorizontalDivider()
        Column(Modifier.padding(horizontal = 20.dp, vertical = 12.dp)) {
            if (selecting) {
                if (images.isNotEmpty() && !includeImages) {
                    TextButton(onClick = { includeImages = true }) { Text("加入圖片文字") }
                }
                if (readingImages) Text("正在讀取圖片 ${results.size + 1} / ${images.size}")
                Text("只傳送所選文字到 ${profile.name}（${config.model}），可能產生費用。", style = MaterialTheme.typography.bodyMedium)
            }
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                if (selecting) {
                    Text("已選 ${selected.size} / ${paragraphs.size} 段", Modifier.weight(1f))
                    TextButton(onClick = close) { Text("取消") }
                    Button(onClick = { attempt++ }, enabled = selected.isNotEmpty() && !readingImages) { Text("送出") }
                } else {
                    Text("${translated.size} / ${selected.size} 段", Modifier.weight(1f))
                    if (translated.isNotEmpty()) TextButton(onClick = {
                        val index = list.firstVisibleItemIndex
                        val offset = list.firstVisibleItemScrollOffset
                        val row = rows[index]
                        val position = if (compare && row is TranslationRow.Text) {
                            minOf(offset, lastSourceLine.getValue(row.paragraph.id))
                        } else offset
                        bottomPadding = 12.dp
                        originalAnchor = if (compare) index to position else null
                        list.requestScrollToItem(index, position)
                        compare = !compare
                    }) { Text(if (compare) "只看原文" else "顯示對照") }
                    if (loading) TextButton(onClick = close) { Text("取消") }
                    if (error != null) Button(onClick = { attempt++ }) { Text("補譯缺段") }
                }
            }
        }
    }
}
