package com.changyow.mediadler.ui.picker

import com.changyow.mediadler.data.post.PostArticle
import com.changyow.mediadler.data.post.PostArticleBlock
import com.changyow.mediadler.data.post.SocialPost
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import org.junit.Test

class PostQuestionTest {
    private val source = SocialPost(
        "private", "時間有變更", "private author",
        article = PostArticle("private", "行程更新", listOf(
            PostArticleBlock.Media("private"),
            PostArticleBlock.Text("## [台北](https://example.invalid/private)場改為八點開場"),
        )),
    ).readingParagraphs()

    @Test fun unorderedRepeatedReferencesUseOriginalTextOnceInReadingOrder() = runBlocking {
        val result = askPost("幾點開場？", source) { input, _ ->
            assertEquals(
                """{"question":"幾點開場？","paragraphs":{"1":"時間有變更","2":"行程更新","3":"台北場改為八點開場"}}""",
                input,
            )
            """{"answer":"八點。","paragraphs":[3,1,3]}"""
        }
        assertEquals("八點。", result.text)
        assertEquals(listOf(1 to "時間有變更", 3 to "台北場改為八點開場"), result.sources.toList())
    }

    @Test fun insufficientInformationIsDistinctFromUnsupportedClaims() = runBlocking {
        val missing = askPost("門票多少錢？", source) { _, _ -> """{"answer":null,"paragraphs":[]}""" }
        assertEquals("原文資訊不足，無法回答這個問題。", missing.text)
        assertTrue(missing.sources.isEmpty())
        for (response in listOf(
            """{"answer":"500 元","paragraphs":[]}""",
            """{"answer":"500 元","paragraphs":[1,4]}""",
            """{"answer":null,"paragraphs":[1]}""",
            """{"answer":" ","paragraphs":[1]}""",
            """{"answer":"500 元"}""",
        )) {
            assertFailsWith<IOException> { askPost("門票多少錢？", source) { _, _ -> response } }
        }
    }
}
