package com.changyow.mediadler.data.post

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class XArticleTest {
    @Test fun keepsEmbeddedVideoInReadingOrderAndLeavesQuotedPostsAsLinks() {
        val article = requireNotNull(postJsonObject("""
            {"title":"Field notes",
             "cover_media":{"media_info":{"original_img_url":"https://pbs.twimg.com/media/cover.jpg"}},
             "content":{
                "blocks":[
                    {"text":"Intro"},
                    {"type":"atomic","entityRanges":[{"key":3}]},
                    {"type":"atomic","entityRanges":[{"key":7}]}
                ],
                "entityMap":[
                    {"key":"7","value":{"type":"TWEET","data":{"tweetId":"99"}}},
                    {"key":"3","value":{"type":"MEDIA","data":{"mediaItems":[{"mediaId":"12"}]}}}
                ]
             },
             "media_entities":[{"media_id":"12","media_info":{
                "original_img_url":"https://pbs.twimg.com/media/preview.jpg",
                "variants":[{"url":"https://video.twimg.com/clip.mp4","bit_rate":900}]
             }}]}
        """))

        val parsed = assertNotNull(parseXArticle(article, "https://x.com/i/article/80"))
        assertEquals(listOf(PostMediaKind.IMAGE, PostMediaKind.VIDEO), parsed.media.map(PostMedia::kind))
        assertEquals(listOf(
            PostArticleBlock.Media("https://pbs.twimg.com/media/cover?format=jpg&name=orig"),
            PostArticleBlock.Text("Intro"),
            PostArticleBlock.Media("https://video.twimg.com/clip.mp4"),
            PostArticleBlock.Text("[X 貼文](https://x.com/i/status/99)"),
        ), parsed.document.blocks)
    }

    @Test fun rejectsCoverWithoutReadableBody() {
        val article = requireNotNull(postJsonObject("""
            {"title":"Preview","preview_text":"Summary",
             "cover_media":{"media_info":{"original_img_url":"https://pbs.twimg.com/media/cover.jpg"}},
             "content":{"blocks":[{"text":" "}]}}
        """))

        assertNull(parseXArticle(article, "https://x.com/i/article/80"))
    }

    @Test fun missingInlineMediaStillRequiresAFullArticleLookup() {
        val article = requireNotNull(postJsonObject("""
            {"title":"Field notes","content_state":{
                "blocks":[{"text":"Intro"},{"type":"atomic","entity_ranges":[{"key":0}]}],
                "entity_map":[{"key":"0","value":{"type":"MEDIA","data":{"media_items":[{"media_id":"12"}]}}}]
            }}
        """))

        assertNull(parseXArticle(article, "https://x.com/i/article/80"))
    }
}
