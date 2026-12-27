package com.changyow.mediadler.data.post

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class PostArchiveRecognitionTest {
    private val id = "56f8f86d-0a9d-4879-8de8-25cfd7d02b32"
    private val source = "來源：<https://x.com/example/status/1>"

    @Test fun sourceLinesAndPartialNotesNeverEstablishOwnership() = runBlocking {
        for (text in listOf(
            source, "$source\n\n", "筆記\n$source", "筆記\n\n$source\n\n其他內容",
            "筆記\n\n來源：<https://example.com/example/status/1>\n\n",
        )) {
            val header = readIndexedArchiveHeader(text.byteInputStream(), 1_000)
            assertFalse(header.isPostBackup)
            assertNull(header.ownedArchiveId("貼文備份 [$id].md", null))
        }
        val cutoff = "筆記\n\n$source\n\n"
        val header = readIndexedArchiveHeader((cutoff + "其他內容").byteInputStream(), cutoff.length)
        assertTrue(header.truncated)
        assertFalse(header.isPostBackup)
    }

    @Test fun oldBodyAndAuthorRemainReadableButAnUnrelatedFilenameCannotClaimOwnership() = runBlocking {
        val markdown = "散步\n\n作者：Alice\n\n$source\n\n"
        val header = readIndexedArchiveHeader(markdown.byteInputStream(), 1_000)
        assertTrue(header.isPostBackup)
        assertNull(header.ownedArchiveId("散步.md", null))
        assertNull(header.ownedArchiveId("其他筆記 [$id].md", null))
        assertEquals(id, header.ownedArchiveId("Alice 散步 [$id].md", null))
    }

    @Test fun inlineImageAloneIsEnoughContentWhenTheBodyIsEmpty() = runBlocking {
        val markdown = "$source\n\n![圖片 1](data:image/png;base64,AA==)\n\n"
        val header = readIndexedArchiveHeader(markdown.byteInputStream(), 1_000)
        assertTrue(header.isPostBackup)
        assertEquals(id, header.ownedArchiveId("貼文備份 [$id].md", null))
    }

    @Test fun linkedArticleMustMatchBothItsTitleAndXSource() = runBlocking {
        val article = "# 海岸\n\n來源：<https://x.com/i/article/12>\n\n正文"
        val header = readIndexedArchiveHeader(article.byteInputStream(), 1_000)
        assertEquals("海岸", header.articleHeading)
        val note = readIndexedArchiveHeader("# 海岸\n\n正文\n\n$source".byteInputStream(), 1_000)
        assertNull(note.articleHeading)
    }
}
