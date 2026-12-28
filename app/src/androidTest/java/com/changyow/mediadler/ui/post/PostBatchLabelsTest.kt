package com.changyow.mediadler.ui.post

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.changyow.mediadler.appContainer
import com.changyow.mediadler.data.post.PostArchiveStore
import com.changyow.mediadler.data.post.PostArticle
import com.changyow.mediadler.data.post.PostArticleBlock
import com.changyow.mediadler.data.post.PostLabels
import com.changyow.mediadler.data.post.PostMetadata
import com.changyow.mediadler.data.post.SocialPost
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PostBatchLabelsTest {
    @Test
    fun resumesAfterCancellationAndFailureWithoutOverwritingEdits() = runBlocking<Unit> {
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposablePostFixture") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val container = context.appContainer
        val locations = mutableListOf<ArchiveLocation.Managed>()
        suspend fun save(text: String, labels: PostLabels = PostLabels(), article: PostArticle? = null): String {
            val post = SocialPost("https://x.com/i/status/6921${locations.size}", text, "私人作者", article = article)
            val archive = container.postArchives.save(post)
            locations += ArchiveLocation.Managed(archive.id)
            container.postEdits.save(archive.id, PostMetadata("私人備註", "私人分類", labels))
            return archive.id
        }
        suspend fun reopen() = PostArchiveStore(File(context.filesDir, "post-archives"), container.engine)
            .list().associateBy { it.id }

        val manualTitle = PostLabels("我的路線", titleEdited = true)
        val manualTags = PostLabels(tags = listOf("京都", "美食"), tagsEdited = true)
        val complete = PostLabels("京都地圖", listOf("京都", "交通"))
        val cleared = PostLabels(titleEdited = true, tagsEdited = true)
        val clearedTags = PostLabels(tagsEdited = true)
        val generated = PostLabels("京都行程", listOf("京都", "賞楓"))
        val inFlight = PostLabels("剛改的標題", titleEdited = true)
        val calls = mutableListOf<Pair<String, PostLabels>>()
        try {
            val title = save("嵐山 https://example.test/photo?token=private", manualTitle, PostArticle(
                "https://x.com/i/article/69210", "散步", listOf(
                    PostArticleBlock.Text("渡月橋"),
                    PostArticleBlock.Text("![圖片 1](data:image/png;base64,UFJJVkFURQ==)"),
                    PostArticleBlock.Text("> **我的備註**\n> 私人文章筆記"),
                ),
            ))
            val tags = save("鴨川", manualTags)
            val done = save("車站", complete)
            val editing = save("金閣寺")
            val empty = save("清水寺", cleared)
            val interrupted = save("東福寺")
            val pending = save("銀閣寺", clearedTags)
            try {
                context.fillMissingPostLabels(locations, { text, known, current ->
                    calls += text to current
                    assertTrue(known.containsAll(complete.tags))
                    assertTrue(known.none { "私人" in it })
                    when (text) {
                        "鴨川" -> throw IOException("fixture")
                        "金閣寺" -> {
                            assertTrue("賞楓" in known)
                            container.postEdits.save(editing, PostMetadata("新備註", "新分類", inFlight))
                        }
                        "東福寺" -> throw CancellationException()
                    }
                    generated
                }) {}
                fail("Batch continued after cancellation")
            } catch (_: CancellationException) {
                assertEquals(listOf(
                    "嵐山\n\n散步\n\n渡月橋" to manualTitle,
                    "鴨川" to manualTags,
                    "金閣寺" to PostLabels(),
                    "東福寺" to PostLabels(),
                ), calls)
            }
            val saved = reopen()
            assertEquals(manualTitle.copy(tags = generated.tags), saved.getValue(title).labels)
            assertEquals(manualTags, saved.getValue(tags).labels)
            assertEquals(complete, saved.getValue(done).labels)
            assertEquals(cleared, saved.getValue(empty).labels)
            assertEquals(inFlight.copy(tags = generated.tags), saved.getValue(editing).labels)
            assertEquals("新備註", saved.getValue(editing).note)
            assertEquals("新分類", saved.getValue(editing).category)
            assertEquals(PostLabels(), saved.getValue(interrupted).labels)
            assertEquals(clearedTags, saved.getValue(pending).labels)

            calls.clear()
            val progress = mutableListOf<Int>()
            val failures = context.fillMissingPostLabels(locations, { text, _, current ->
                calls += text to current
                if (text == "東福寺") throw IOException("fixture")
                generated
            }) { progress += it }
            assertEquals(1, failures)
            assertEquals(locations.size, progress.last())
            assertEquals(listOf("鴨川" to manualTags, "東福寺" to PostLabels(), "銀閣寺" to clearedTags), calls)
            val resumed = reopen()
            assertEquals(manualTags.copy(shortTitle = generated.shortTitle), resumed.getValue(tags).labels)
            assertEquals(PostLabels(), resumed.getValue(interrupted).labels)
            assertEquals(clearedTags.copy(shortTitle = generated.shortTitle), resumed.getValue(pending).labels)

            calls.clear()
            assertEquals(0, context.fillMissingPostLabels(locations, { text, _, current ->
                calls += text to current
                generated
            }) {})
            assertEquals(listOf("東福寺" to PostLabels()), calls)
            val finished = reopen()
            assertEquals(generated, finished.getValue(interrupted).labels)
            for (id in listOf(title, done, editing, empty)) assertEquals(saved.getValue(id), finished.getValue(id))
            for (id in listOf(tags, pending)) assertEquals(resumed.getValue(id), finished.getValue(id))
        } finally {
            locations.forEach { check(container.postArchives.delete(it.id)) }
        }
    }
}
