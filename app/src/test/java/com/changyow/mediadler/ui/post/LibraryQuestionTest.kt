package com.changyow.mediadler.ui.post

import com.changyow.mediadler.data.semantic.SemanticHit
import com.changyow.mediadler.data.semantic.semanticPassages
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import org.junit.Test

class LibraryQuestionTest {
    private val question = "之前收藏過哪些自架相簿方案？"
    private val article = SemanticHit("private-article", "Self-hosted photos with Immich", 0.8f, true)

    @Test fun mixedLanguageEvidenceKeepsLocalTargetsAndOnlySendsNumberedText() = runBlocking {
        val body = "自架相簿可用 PhotoPrism。"
        val passages = semanticPassages("private-post", "明天有雨。\n$body") +
            semanticPassages("medical", "哪些醫療檢查需要空腹？") +
            semanticPassages(article.key, article.text, article = true)
        val hits = questionMatches(question, passages, listOf(article, SemanticHit("private-post", body, 0.7f, false)))
        val items = askLibrary(question, hits) { input, _ ->
            assertEquals("""{"question":"$question","passages":{"1":"$body","2":"${article.text}"}}""", input)
            """[{"answer":"Immich","sources":[2,2]},{"answer":"PhotoPrism","sources":[1]}]"""
        }
        assertEquals(listOf("Immich", "PhotoPrism"), items.map { it.text })
        assertEquals(listOf(article), items.first().sources)
        val source = items.last().sources.single()
        assertEquals("private-post", source.key)
        assertEquals(body, source.text)
    }

    @Test fun aLongPostCannotCrowdOutAnotherMatchingPostWithoutEmbeddings() = runBlocking {
        val guide = (1..10).joinToString("\n") { "Immich 安裝步驟 $it" }
        val passages = semanticPassages("recent", guide) + semanticPassages("older", "PhotoPrism 安裝指南")
        val matches = questionMatches("Immich PhotoPrism", passages, emptyList())
        assertEquals(setOf("recent", "older"), matches.map { it.key }.toSet())
    }

    @Test fun insufficientEvidenceIsSeparateFromMissingOrInventedSources() = runBlocking {
        val hits = listOf(article)
        assertTrue(askLibrary(question, hits) { _, _ -> "[]" }.isEmpty())
        for (response in listOf(
            "沒有相關資訊",
            """[{"answer":"未引用","sources":[]}]""",
            """[{"answer":" ","sources":[1]}]""",
            """[{"answer":"Immich","sources":[1]},{"answer":"虛構","sources":[1,2]}]""",
            """[{"answer":"虛構","sources":[0]}]""",
            """[{"answer":"虛構","sources":[1],"url":"https://fake.invalid"}]""",
        )) {
            assertFailsWith<IOException> { askLibrary(question, hits) { _, _ -> response } }
        }
    }
}
