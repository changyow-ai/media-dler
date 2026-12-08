package com.changyow.mediadler.data.post

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class XInstagramPostParserTest {
    @Test fun instagramKeepsMixedCarouselOrderAndIgnoresOtherPosts() {
        val html = """
            <script type="application/json" data-sjs>{"items":[
                {"code":"suggestion","media_type":1,"caption":{"text":"Unrelated"}},
                {"code":"post","media_type":8,"carousel_media_count":2,"caption":{"text":"My caption"},
                 "carousel_media":[
                    {"media_type":2,"video_versions":[{"url":"https://scontent.cdninstagram.com/first.mp4"}]},
                    {"media_type":1,"image_versions2":{"candidates":[
                        {"url":"https://scontent.cdninstagram.com/small.jpg","width":120,"height":120},
                        {"url":"https://scontent.cdninstagram.com/big.jpg","width":800,"height":800}
                    ]}}
                 ]}
            ]}</script>
        """.trimIndent()
        val parsed = requireNotNull(parseInstagramPost(html, "https://www.instagram.com/p/post/", "post"))

        assertEquals("My caption", parsed.post.text)
        assertEquals(listOf(PostMediaKind.VIDEO, PostMediaKind.IMAGE), parsed.post.media.map(PostMedia::kind))
        assertEquals("https://scontent.cdninstagram.com/big.jpg", parsed.post.media.last().url)
        assertEquals(2, parsed.mediaCount)
    }

    @Test fun xPreservesLongTextAndSelectsTheBestMp4ForTheRequestedPost() {
        val json = """
            {"rest_id":"20","details":{"full_text":"Truncated preview","truncated":true},
             "note_tweet":{"note_tweet_results":{"result":{"text":"Original long post"}}},
             "media_entities2":[{"media_entity":{"type":"video","video_info":{"variants":[
                 {"url":"https://video.twimg.com/low.mp4","bitrate":500},
                 {"url":"https://video.twimg.com/high.mp4","bitrate":1500}
             ]}}}]}
        """.trimIndent().replace("\n", "").replace("\"", "\\x22")
        val html = """<script>window.cache={value:"$json"}</script>"""
        val source = "https://x.com/i/status/20"
        val parsed = requireNotNull(parseXPost(html, source, "20"))

        assertEquals("Original long post", parsed.post.text)
        assertEquals("https://video.twimg.com/high.mp4", parsed.post.media.single().url)
        assertTrue(parsed.complete)
        assertNull(parseXPost(html, source, "21"))
    }
}
