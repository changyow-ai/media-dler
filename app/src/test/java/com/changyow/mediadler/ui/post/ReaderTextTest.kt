package com.changyow.mediadler.ui.post

import com.changyow.mediadler.data.post.PostMarkdownDocument
import com.changyow.mediadler.data.post.PostMarkdownSection
import org.junit.Assert.assertEquals
import org.junit.Test

class ReaderTextTest {
    @Test fun targetsTheIndexedTailEvenWhenEarlierRepeatsOverlapTheChunkBoundary() {
        val body = "🌿".repeat(250)
        val tail = "🌿".repeat(30)
        val post = PostMarkdownDocument("散步", body, uniqueVideo = false)
        val article = post.copy(text = "", sections = listOf(PostMarkdownSection.Paragraph("**$body**")))
        fun range(document: PostMarkdownDocument) =
            ReaderText(document, ReaderSearch.SEMANTIC).search(listOf(tail)).single().range
        assertEquals(440 until 500, range(post))
        assertEquals(442 until 502, range(article))
    }
}
