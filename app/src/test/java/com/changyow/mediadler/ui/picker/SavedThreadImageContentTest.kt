package com.changyow.mediadler.ui.picker

import com.changyow.mediadler.data.post.PostArchiveStore
import com.changyow.mediadler.data.post.PostArticle
import com.changyow.mediadler.data.post.PostArticleBlock
import com.changyow.mediadler.data.post.PostEntry
import com.changyow.mediadler.data.post.asArticleMarkdown
import com.changyow.mediadler.data.post.readPostMarkdown
import com.changyow.mediadler.data.post.threadPost
import kotlin.test.assertEquals
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SavedThreadImageContentTest {
    @get:Rule val root = TemporaryFolder()

    private suspend fun savedArticleText(title: String, body: String): List<String> {
        val store = PostArchiveStore(root.root) { _, _, _, _ -> error("Unexpected download") }
        val article = PostArticle("https://x.com/i/article/99", title, listOf(PostArticleBlock.Text(body)))
        val saved = store.save(threadPost(listOf(
            PostEntry("1", "https://x.com/i/status/1", "First"),
            PostEntry("2", "https://x.com/i/status/2", "Next", replyTo = "1", article = article),
        )))
        val main = checkNotNull(store.markdownFile(saved.id))
        val linked = checkNotNull(store.articleMarkdownFile(saved.id))
        val document = readPostMarkdown(main.inputStream(), main.name, null) { null }
        val articles = readPostMarkdown(linked.inputStream(), linked.name, null) { null }
        val content = ThreadImageContent(document.copy(entries = saved.entries), articles)
        return checkNotNull(content.entries.last().articleText).map { it.display(null) }
    }

    @Test fun includesArticleAfterItsHeadingIsFlattenedInMarkdown() = runBlocking {
        assertEquals(listOf("Full story"), savedArticleText("  Field\nnotes  ", "Full story"))
    }

    @Test fun distinguishesEscapedTextFromMarkup() = runBlocking {
        val body = "**Type** " + "List<String> & &lt;".asArticleMarkdown()
        assertEquals(listOf("Type List<String> & &lt;"), savedArticleText("Example", body))
    }
}
