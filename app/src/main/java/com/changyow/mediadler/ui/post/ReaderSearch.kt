package com.changyow.mediadler.ui.post

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import com.changyow.mediadler.data.post.PostMarkdownDocument
import com.changyow.mediadler.data.post.PostMarkdownSection
import com.changyow.mediadler.data.post.articleText
import com.changyow.mediadler.data.post.unescapePostMarkdown
import com.changyow.mediadler.data.semantic.semanticPassageOffset

internal enum class ReaderSearch { IN_PAGE, KEYWORD, SEMANTIC }

internal class ReaderPassage(
    val item: Int,
    private val source: String,
    private val prefix: String = "",
    private val articleText: ((Boolean) -> String)? = null,
) {
    val display = if (prefix.isEmpty()) source else prefix + source
    private val plain by lazy { articleText?.invoke(false) ?: source }
    private val masked by lazy { checkNotNull(articleText)(true) }

    fun matches(term: String, semantic: Boolean): List<ReaderMatch> {
        require(term.isNotEmpty())
        val exact = if (semantic) plain.semanticPassageOffset(term) else null
        if (exact == -1) return emptyList()
        if (exact != null && plain == source) {
            val start = prefix.length + exact
            return listOf(ReaderMatch(this, display, start until start + term.length))
        }
        fun String.offsets() = buildList<Int> {
            val step = if (semantic) 1 else term.length
            var start = this@offsets.indexOf(term, ignoreCase = !semantic)
            while (start >= 0) {
                add(start)
                start = this@offsets.indexOf(term, start + step, ignoreCase = !semantic)
            }
        }
        val offsets = plain.offsets()
        if (offsets.isEmpty()) return emptyList()
        val aligned = if (plain != source && masked.length == source.length) {
            masked.offsets().takeIf { it.size == offsets.size }
        } else null
        val text = if (aligned != null || plain == source) display else prefix + plain
        return offsets.mapIndexedNotNull { index, offset ->
            if (exact != null && exact != offset) return@mapIndexedNotNull null
            val start = prefix.length + (aligned?.get(index) ?: offset)
            ReaderMatch(this, text, start until start + term.length)
        }
    }
}

internal class ReaderMatch(val passage: ReaderPassage, val text: String, val range: IntRange)

internal class ReaderText(document: PostMarkdownDocument, private val mode: ReaderSearch) {
    class Entry(val body: ReaderPassage, val quote: ReaderPassage?, val title: ReaderPassage?)

    val threaded = document.entries.isNotEmpty()
    val hasHeader = !threaded || document.category != null || document.note != null || document.mediaWarning != null
    private val header = (if (document.labels.shortTitle != null) 1 else 0) + (if (document.labels.tags.isNotEmpty()) 1 else 0)
    private val firstItem = header + if (hasHeader) 1 else 0
    val body = ReaderPassage(header, document.text)
    val note = document.note?.let { ReaderPassage(header, it) }
    val title = document.articleTitle?.let { ReaderPassage(header, it, prefix = "X 文章：") }
    val entries = buildList {
        var item = firstItem
        for (entry in document.entries) {
            val body = ReaderPassage(item, entry.text)
            val quote = entry.quote?.let { ReaderPassage(item, it.text) }
            item += 1 + entry.mediaCount
            val title = entry.articleTitle?.let { ReaderPassage(item++, it, prefix = "X 文章：") }
            add(Entry(body, quote, title))
        }
    }
    val paragraphs = document.sections.mapIndexedNotNull { index, section ->
        if (section !is PostMarkdownSection.Paragraph) return@mapIndexedNotNull null
        index to ReaderPassage(firstItem + index, section.text) { preserveOffsets ->
            if (mode == ReaderSearch.KEYWORD) section.text.articleText(preserveOffsets)
            else section.markdown.articleText(preserveOffsets).unescapePostMarkdown()
        }
    }.toMap()

    fun search(terms: List<String>): List<ReaderMatch> {
        if (terms.isEmpty()) return emptyList()
        val inPage = mode == ReaderSearch.IN_PAGE
        val semantic = mode == ReaderSearch.SEMANTIC
        val fields = buildList {
            if (!threaded) add(body)
            if (inPage && note != null) add(note)
            for (entry in entries) {
                add(entry.body)
                if (inPage && entry.quote != null) add(entry.quote)
                if (inPage && entry.title != null) add(entry.title)
            }
            addAll(paragraphs.values)
            if (!inPage && !semantic && note != null) add(note)
            if (!threaded && title != null) add(title)
            if (threaded && !inPage) entries.mapNotNullTo(this, Entry::title)
        }
        if (inPage) return fields.flatMap { it.matches(terms.single(), semantic = false) }
        for (term in terms) {
            for (field in fields) {
                val hits = field.matches(term, semantic)
                if (hits.isNotEmpty()) {
                    return hits + terms.filterNot { it == term }.flatMap { field.matches(it, semantic) }
                        .filter { it.text == hits.first().text }
                }
            }
        }
        return emptyList()
    }
}

@Composable
internal fun ReaderSearchBar(
    query: String,
    onQueryChange: (String) -> Unit,
    index: Int,
    count: Int,
    select: (Int) -> Unit,
    close: () -> Unit,
) {
    val focus = remember { FocusRequester() }
    val manager = LocalFocusManager.current
    LaunchedEffect(Unit) { if (query.isEmpty()) focus.requestFocus() }
    Row(
        Modifier.widthIn(max = 760.dp).fillMaxWidth().padding(start = 12.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        OutlinedTextField(
            value = query,
            onValueChange = onQueryChange,
            modifier = Modifier.weight(1f).focusRequester(focus),
            placeholder = { Text("篇內搜尋") },
            singleLine = true,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { manager.clearFocus() }),
        )
        if (query.isNotBlank()) Text(if (count == 0) "0/0" else "${index + 1}/$count", Modifier.padding(start = 8.dp))
        IconButton(enabled = count > 1, onClick = { select(if (index == 0) count - 1 else index - 1) }) {
            Icon(Icons.Filled.KeyboardArrowUp, contentDescription = "上一筆")
        }
        IconButton(enabled = count > 1, onClick = { select((index + 1) % count) }) {
            Icon(Icons.Filled.KeyboardArrowDown, contentDescription = "下一筆")
        }
        IconButton(onClick = close) { Icon(Icons.Filled.Close, contentDescription = "關閉篇內搜尋") }
    }
}
