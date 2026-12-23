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

    @Test fun fxTwitterKeepsTheRequestedTextAndDetectsVideoInTheQuote() {
        val response = requireNotNull(postJsonObject("""
            {"code":200,"status":{
                "type":"status","provider":"twitter","id":"20",
                "text":"First\n\nLast https://example.org","raw_text":{"text":"First\n\nLast https://t.co/abc"},
                "author":{"name":"Sam Lee","screen_name":"sam"},
                "media":{},
                "quote":{"id":"21","text":"Quoted post","author":{"screen_name":"other"},
                         "media":{"videos":[{"type":"video"}]}}
            }}
        """))

        val post = requireNotNull(parseFxTwitterPost(response, "20"))
        assertEquals("First\n\nLast https://example.org", post.text)
        assertEquals("Sam Lee (@sam)", post.author)
        assertTrue(post.hasMedia)
        assertNull(parseFxTwitterPost(response, "21"))
    }

    @Test fun fxTwitterRejectsUnavailablePostsAndArticlePreviews() {
        val fields = """"id":"20","provider":"twitter","text":"Preview","media":{}"""
        for (json in listOf(
            """{"code":503,"status":{"type":"status",$fields}}""",
            """{"code":200,"status":{"type":"tombstone",$fields}}""",
            """{"code":200,"status":{"type":"status",$fields,"article":{"title":"Article"}}}""",
        )) {
            assertNull(parseFxTwitterPost(requireNotNull(postJsonObject(json)), "20"))
        }
    }

    @Test fun xFollowsOnlyConsecutiveSelfThreadPostsFromTheSharedPost() {
        val source = "https://x.com/i/status/20"
        val author = """"core":{"user_results":{"result":{"rest_id":"7","core":{"screen_name":"sam"}}}}"""
        val root = """{"rest_id":"20",$author,"details":{"full_text":"First"}}"""
        val second = """
            {"rest_id":"21",$author,"reply_to_results":{"rest_id":"20"},
             "details":{"full_text":"Second https://t.co/photo","display_text_range":[0,6]},
             "media_entities2":[{"type":"photo","media_url_https":"https://pbs.twimg.com/media/pic.jpg"}]}
        """.trimIndent()
        val html = """
            <script type="application/json">{"tweet_result_by_rest_id":{"result":$root}}</script>
            <script type="application/json">{"items":[
              {"display_type":"SelfThread","tweet_results":{"result":$root}},
              {"display_type":"SelfThread","tweet_results":{"result":$second}},
              {"display_type":"SelfThread","tweet_results":{"result":{
                "rest_id":"22",$author,"reply_to_results":{"rest_id":"21"},"details":{"full_text":"Third"}
              }}},
              {"display_type":"SelfThread","tweet_results":{"result":$second}},
              {"display_type":"Tweet","tweet_results":{"result":{
                "rest_id":"23",$author,"reply_to_results":{"rest_id":"20"},"details":{"full_text":"Separate comment"}
              }}},
              {"display_type":"SelfThread","tweet_results":{"result":{
                "rest_id":"24","core":{"user_results":{"result":{"rest_id":"8","core":{"screen_name":"sam"}}}},
                "reply_to_results":{"rest_id":"22"},"details":{"full_text":"Reader"}
              }}},
              {"display_type":"SelfThread","tweet_results":{"result":{
                "rest_id":"25",$author,"reply_to_results":{"rest_id":"24"},"details":{"full_text":"Answer to reader"}
              }}}
            ]}</script>
        """.trimIndent()

        val post = requireNotNull(parseXPost(html, source, "20")).post
        assertEquals("First\n\nSecond\n\nThird", post.text)
        assertEquals("https://pbs.twimg.com/media/pic?format=jpg&name=orig", post.media.single().url)
        assertEquals("Second\n\nThird", requireNotNull(parseXPost(html, "https://x.com/i/status/21", "21")).post.text)
    }

    @Test fun xKeepsTheRootArticleAndFollowsRepliesThroughAnArticleLink() {
        val author = """"core":{"user_results":{"result":{"rest_id":"7"}}}"""
        val html = """
            <script type="application/json">{"items":[
              {"display_type":"SelfThread","tweet_results":{"result":{
                "rest_id":"20",$author,"details":{"full_text":"First"},
                "article":{"rest_id":"80","title":"Original","content_state":{"blocks":[{"text":"Body"}]}}
              }}},
              {"display_type":"SelfThread","tweet_results":{"result":{
                "rest_id":"21",$author,"reply_to_results":{"rest_id":"20"},
                "details":{"full_text":"See https://t.co/example"},
                "url_entities":[{"url":"https://t.co/example","expanded_url":"https://x.com/i/article/81"}]
              }}},
              {"display_type":"SelfThread","tweet_results":{"result":{
                "rest_id":"22",$author,"reply_to_results":{"rest_id":"21"},"details":{"full_text":"Last"}
              }}}
            ]}</script>
        """.trimIndent()

        val parsed = requireNotNull(parseXPost(html, "https://x.com/i/status/20", "20"))
        assertEquals("Original", parsed.article?.document?.title)
        assertEquals("First\n\nSee https://x.com/i/article/81\n\nLast", parsed.post.text)
    }
}
