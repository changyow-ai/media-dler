package com.changyow.mediadler.ui.post

import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.changyow.mediadler.data.post.IndexedPostArchive
import com.changyow.mediadler.data.post.PostArchive
import com.changyow.mediadler.data.semantic.SemanticIndex
import com.changyow.mediadler.data.semantic.semanticPassages
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SemanticSearchTest {
    @Test
    fun ranksBestPublicPassageAndOnlyEmbedsChangedContent() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val root = Files.createTempDirectory(context.cacheDir.toPath(), "semantic-test").toFile()
        val cache = File(root, "vectors.db")
        val archive = PostArchive(
            "a", "https://x.com/i/status/123", "景點推薦\n京都の紅葉おすすめスポット", null, "私人備註", 0, emptyList(),
        )
        val external = IndexedPostArchive(
            Uri.parse("content://test/other"), Uri.parse("content://test"), "外部", "京都春季賞櫻", null,
            null, null, "私密", "https://x.com/i/status/456", 0, false, null,
        )
        val locations = listOf(
            ArchiveLocation.Managed("a"),
            ArchiveLocation.Library(external.parentUri, external),
            ArchiveLocation.Library(external.parentUri, external.copy(
                markdownUri = Uri.parse("content://test/unrelated"), sourceUrl = null, text = "無關的筆記",
            )),
        )
        val indexed = mutableListOf<String>()
        val queries = mutableListOf<String>()
        suspend fun search(body: String, model: String = "same", dimensions: Int = 2) =
            SemanticIndex(cache, model, dimensions).search(
                "京都賞楓", context.postPassages(locations, listOf(archive.copy(text = body))),
                encode = { text, isQuery ->
                    if (isQuery) queries.add(text) else indexed.add(text)
                    val vector = when (text) {
                        "京都賞楓", "京都の紅葉おすすめスポット" -> floatArrayOf(1f, 0f)
                        "京都春季賞櫻" -> floatArrayOf(4f, 3f)
                        else -> floatArrayOf(0f, 1f)
                    }
                    vector.copyOf(dimensions)
                },
            )
        try {
            val hits = search(archive.text)
            assertEquals(listOf("archive-a", "document-content://test/other"), hits.map { it.key })
            assertEquals("京都の紅葉おすすめスポット", hits.first().text)
            assertEquals(listOf(hits.first()), hits.relatedPassages())
            assertEquals(listOf("景點推薦", "京都の紅葉おすすめスポット", "京都春季賞櫻"), indexed)
            indexed.clear()
            val partial = SemanticIndex(cache, "same", 2).search(
                "京都賞楓", semanticPassages("archive-a", archive.text),
                encode = { _, isQuery ->
                    check(isQuery)
                    floatArrayOf(1f, 0f)
                },
                complete = false,
            )
            assertEquals(listOf(hits.first()), partial)
            assertEquals(hits, search(archive.text))
            assertTrue(indexed.isEmpty())
            val edited = "景點推薦\n冬季旅遊"
            assertEquals("京都春季賞櫻", search(edited).first().text)
            assertEquals(listOf("冬季旅遊"), indexed)
            indexed.clear()
            search(edited, model = "updated")
            assertEquals(3, indexed.size)
            indexed.clear()
            search(edited, model = "updated", dimensions = 3)
            assertEquals(3, indexed.size)
            assertEquals(List(5) { "京都賞楓" }, queries)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun longUnpunctuatedPassagePreservesUnicodeAndTail() {
        val original = "京".repeat(219) + "🍁".repeat(444) + "最後一段"
        val parts = semanticPassages("test", original)
        assertTrue(parts.all { it.text.codePointCount(0, it.text.length) <= 220 && !it.text.last().isHighSurrogate() })
        assertEquals(original, parts.joinToString("") { it.text })
    }
}
