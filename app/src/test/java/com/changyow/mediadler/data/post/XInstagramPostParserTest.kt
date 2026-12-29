package com.changyow.mediadler.data.post

import com.changyow.mediadler.core.extract.UrlExtractor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class XInstagramPostParserTest {
    @Test fun xRejectsMissingOrMalformedStatusIdsInSharedText() {
        for (url in listOf(
            "https://x.com/SpaceTelescope/status/not-a-number",
            "https://x.com/SpaceTelescope/status/[id]",
            "https://twitter.com/i/status/%",
            "https://www.x.com/user/status",
            "https://mobile.x.com/i/status/?s=20",
            "http://twitter.com/user/status/123abc/photo/1",
            "https://www.twitter.com/i/web/status/123456789012345678901",
            "https://mobile.twitter.com/user/status//video/1",
            "https://M.TWITTER.COM/user/STATUS/bad#123",
        )) {
            val shared = requireNotNull(UrlExtractor.firstUrl("看看 ($url)."))
            assertTrue(url, XPostExtractor.hasInvalidStatusId(shared))
        }
    }

    @Test fun xKeepsPostAndArticleLinksAndLeavesUnrelatedUrlsAlone() {
        for (url in listOf(
            "https://x.com/user/status/123/photo/1",
            "https://x.com/user/status/%31%32%33",
            "https://twitter.com/i/web/status/123?ref=share",
            "http://mobile.twitter.com/i/status/123/video/1/",
            "https://x.com/user/article/123",
            "https://x.com/i/article/123",
        )) {
            val shared = requireNotNull(UrlExtractor.firstUrl("看看 ($url)."))
            assertFalse(url, XPostExtractor.hasInvalidStatusId(shared))
            assertEquals(url, SocialPostPlatform.X, SocialPostPlatform.fromUrl(shared))
        }
        for (url in listOf(
            "https://x.com/user",
            "https://x.com/search?q=/user/status/bad",
            "https://x.com/user/statuses",
            "https://twitter.com/user/status/123/quotes",
            "https://x.com.example.org/user/status/bad",
            "https://example.org/user/status/bad",
        )) {
            assertFalse(url, XPostExtractor.hasInvalidStatusId(url))
        }
    }

    @Test fun xRestoresPhotosByPositionAroundVideosEvenWhenTheSamePictureAppearsTwice() {
        val image = "https://pbs.twimg.com/media/photo?format=png&name=small"
        val links = requireNotNull(postJsonObject("""{"3":"$image","1":"$image"}"""))
        val video = PostMedia("https://video.twimg.com/clip.mp4", PostMediaKind.VIDEO)
        val original = "https://pbs.twimg.com/media/photo?format=png&name=orig"

        val media = requireNotNull(restoreXPhotos(listOf(video, requireNotNull(xPhoto(image))), links))

        assertEquals(listOf(original, video.url, original), media.map(PostMedia::url))
    }

    @Test fun xWaitsForEveryPhotoAndRejectsConflictingOrUnrelatedImages() {
        fun read(value: String) = restoreXPhotos(emptyList(), requireNotNull(postJsonObject(value)))
        val image = "https://pbs.twimg.com/media/photo.jpg"
        assertNull(read("""{"1":"$image","2":null}"""))
        assertNull(read("""{"1":"https://example.org/media/other.jpg"}"""))
        assertNull(read("""{"1":"https://pbs.twimg.com/profile_images/avatar.jpg"}"""))

        val known = listOf(requireNotNull(xPhoto(image)))
        val missingSlot = requireNotNull(postJsonObject("""{"1":"$image","3":"$image"}"""))
        val other = "https://pbs.twimg.com/media/other.jpg"
        val conflicting = requireNotNull(postJsonObject("""{"1":"$other","2":"$other"}"""))
        assertNull(restoreXPhotos(known, missingSlot))
        assertNull(restoreXPhotos(known, conflicting))
    }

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

        assertEquals("Original long post", parsed.toSocialPost().text)
        assertEquals("https://video.twimg.com/high.mp4", parsed.toSocialPost().media.single().url)
        assertTrue(parsed.complete)
        assertNull(parsed.toSocialPost().entries.single().publishedAt)
        assertFalse(parsed.toSocialPost().threadInterrupted)
        assertNull(parseXPost(html, source, "21"))
    }

    @Test fun fxTwitterKeepsTheRequestedTextWithoutImportingTheQuotedPost() {
        val response = requireNotNull(postJsonObject("""
            {"code":200,"status":{
                "type":"status","provider":"twitter","id":"20",
                "text":"First\n\nLast https://example.org","raw_text":{"text":"First\n\nLast https://t.co/abc"},
                "author":{"name":"Sam Lee","screen_name":"sam"},"created_timestamp":1704067200,
                "media":{},
                "quote":{"id":"21","text":"Quoted post","author":{"screen_name":"other"},
                         "media":{"videos":[{"type":"video","url":"https://video.twimg.com/other.mp4"}]}}
            }}
        """))

        val post = requireNotNull(parseFxTwitterPost(response, "20")).toSocialPost()
        assertEquals("First\n\nLast https://example.org", post.text)
        assertEquals("Sam Lee (@sam)", post.author)
        assertTrue(post.media.isEmpty())
        val entry = post.entries.single()
        assertEquals("2024-01-01T00:00:00Z", entry.publishedAt)
        assertEquals(PostQuote("https://x.com/i/status/21", "Quoted post", "@other"), entry.quote)
        assertNull(parseFxTwitterPost(response, "21"))
    }

    @Test fun fxTwitterRejectsUnavailablePostsAndRequiresFullArticleContent() {
        val fields = """"id":"20","provider":"twitter","text":"Preview","media":{}"""
        for (json in listOf(
            """{"code":503,"status":{"type":"status",$fields}}""",
            """{"code":200,"status":{"type":"tombstone",$fields}}""",
        )) {
            assertNull(parseFxTwitterPost(requireNotNull(postJsonObject(json)), "20"))
        }
        val preview = """{"code":200,"status":{"type":"status",$fields,"article":{"title":"Article"}}}"""
        val parsed = requireNotNull(parseFxTwitterPost(requireNotNull(postJsonObject(preview)), "20"))
        assertFalse(parsed.complete)
        assertNull(parsed.article)
    }

    @Test fun fxTwitterFollowsOnlyDirectSelfRepliesAndKeepsMixedMediaInOrder() {
        val author = """"type":"status","provider":"twitter","author":{"id":"7"}"""
        val root = """{$author,"id":"20","text":"","media":{"all":[
            {"type":"video","url":"https://video.twimg.com/small.mp4","formats":[
                {"url":"https://video.twimg.com/large.mp4?tag=1","bitrate":1200},
                {"url":"https://other.example/invalid.mp4","bitrate":4000}]},
            {"type":"photo","url":"https://pbs.twimg.com/media/pic.jpg?name=orig"}
        ]}}"""
        val response = requireNotNull(postJsonObject("""
            {"code":200,"status":$root,"thread":[
                {$author,"id":"19","text":"Earlier","media":{}},
                $root,
                {$author,"id":"22","replying_to":{"status":"21"},"text":"Last","media":{}},
                {"type":"status","provider":"twitter","author":{"id":"8"},"id":"23",
                    "replying_to":{"status":"20"},"text":"Reader","media":{}},
                {$author,"id":"24","replying_to":{"status":"23"},"text":"Answer","media":{}},
                {$author,"id":"21","replying_to":{"status":"20"},"text":"Next",
                    "media":{"videos":[{"type":"gif","url":"https://video.twimg.com/loop.mp4"}]}}
            ]}
        """))
        val post = requireNotNull(parseFxTwitterPost(response, "20")).toSocialPost()
        assertEquals("Next\n\nLast", post.text)
        assertFalse(post.threadInterrupted)
        assertEquals(listOf(
            "https://video.twimg.com/large.mp4?tag=1",
            "https://pbs.twimg.com/media/pic?format=jpg&name=orig",
            "https://video.twimg.com/loop.mp4",
        ), post.media.map(PostMedia::url))
    }

    @Test fun xMergesPartialCopiesAndKeepsAnEmbeddedArticleInASelfReply() {
        val author = """"core":{"user_results":{"result":{"rest_id":"7"}}}"""
        val html = """
            <script type="application/json">{"rest_id":"20",$author,"details":{"full_text":"See https://t.co/link"},
              "url_entities":[{"url":"https://t.co/link","expanded_url":"https://x.com/reader/article/90"}]}</script>
            <script type="application/json">{"rest_id":"20",$author,
              "media_entities2":[{"type":"photo","media_url_https":"https://pbs.twimg.com/media/root.png"}]}</script>
            <script type="application/json">{"display_type":"SelfThread","tweet_results":{"result":{
              "rest_id":"21",$author,"legacy":{"in_reply_to_status_id_str":"20","full_text":"Read on"},
              "article":{"rest_id":"80","title":"Story","content_state":{"blocks":[{"text":"Full body"}]},
                "cover_media_results":{"result":{"media_info":{"original_img_url":"https://pbs.twimg.com/media/cover.jpg"}}}}
            }}}</script>
        """.trimIndent()
        val post = requireNotNull(parseXPost(html, "https://x.com/i/status/20", "20")).toSocialPost()
        assertEquals("See https://x.com/reader/article/90\n\nRead on", post.text)
        assertEquals("Story", post.article?.title)
        assertEquals(PostArticleBlock.Text("Full body"), post.article?.blocks?.last())
        assertEquals(listOf(
            "https://pbs.twimg.com/media/root?format=png&name=orig",
            "https://pbs.twimg.com/media/cover?format=jpg&name=orig",
        ), post.media.map(PostMedia::url))
    }

    @Test fun xMergesQuoteMetadataOnlyFromCopiesOfTheSameQuote() {
        val html = """
            <script type="application/json">{"rest_id":"20","legacy":{"full_text":"First"},
              "quoted_status_result":{"result":{"rest_id":"19","legacy":{"full_text":"Original"}}}}</script>
        """
        fun merge(quotedId: String): PostQuote? {
            val fx = requireNotNull(postJsonObject("""
                {"code":200,"status":{"type":"status","provider":"twitter","id":"20","text":"First","media":{},
                  "quote":{"id":"$quotedId","text":"Original","author":{"screen_name":"speaker"},"created_timestamp":1704067200}}}
            """))
            val parsed = mergeXPosts(listOfNotNull(
                parseXPost(html, "https://x.com/i/status/20", "20"), parseFxTwitterPost(fx, "20"),
            ))
            return requireNotNull(parsed).toSocialPost().entries.single().quote
        }
        assertEquals(PostQuote("https://x.com/i/status/19", "Original", "@speaker", "2024-01-01T00:00:00Z"), merge("19"))
        assertEquals(PostQuote("https://x.com/i/status/19", "Original"), merge("18"))
    }

    @Test fun xCombinesPartialThreadsAndUsesOneDirectVideoForTheSameAsset() {
        val author = """"core":{"user_results":{"result":{"rest_id":"7"}}}"""
        val html = """
            <script type="application/json">{"rest_id":"20",$author,"details":{"full_text":"First"},
              "media_entities2":[{"type":"video","video_info":{"variants":[
                {"url":"https://video.twimg.com/ext_tw_video/77/pl/stream.m3u8"}]}}]}</script>
            <script type="application/json">{"display_type":"SelfThread","tweet_results":{"result":{
              "rest_id":"21",$author,"reply_to_results":{"rest_id":"20"},"details":{"full_text":"Second"}
            }}}</script>
        """.trimIndent()
        val fx = requireNotNull(postJsonObject("""
            {"code":200,"status":{"type":"status","provider":"twitter","author":{"id":"7"},"id":"20","text":"",
             "media":{"videos":[{"type":"video","url":"https://video.twimg.com/ext_tw_video/77/vid/direct.mp4"}]}},
             "thread":[{"type":"status","provider":"twitter","author":{"id":"7"},"id":"22","text":"Third",
                "replying_to":{"status":"21"},"media":{}}]}
        """))
        val parsed = mergeXPosts(listOfNotNull(
            parseXPost(html, "https://x.com/i/status/20", "20"), parseFxTwitterPost(fx, "20"),
        ))
        val post = requireNotNull(parsed).toSocialPost()
        assertEquals("First\n\nSecond\n\nThird", post.text)
        assertFalse(post.threadInterrupted)
        assertEquals("https://video.twimg.com/ext_tw_video/77/vid/direct.mp4", post.media.single().url)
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

        val parsed = requireNotNull(parseXPost(html, source, "20"))
        val post = parsed.toSocialPost()
        assertEquals("First\n\nSecond\n\nThird", post.text)
        assertFalse(post.threadInterrupted)
        assertEquals("https://pbs.twimg.com/media/pic?format=jpg&name=orig", post.media.single().url)
        val middle = requireNotNull(parseXPost(html, "https://x.com/i/status/21", "21")).toSocialPost()
        assertEquals("Second\n\nThird", middle.text)
        assertFalse(middle.threadInterrupted)
        val cut = parsed.toSocialPost { it.takeUnless { reply -> reply.id == "22" } }
        assertTrue(cut.threadInterrupted)
        assertEquals("First\n\nSecond", cut.text)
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
        assertEquals("First\n\nSee https://x.com/i/article/81\n\nLast", parsed.toSocialPost().text)
    }

    @Test fun xKeepsQuotedTextAndEveryMediaOccurrenceWithItsOwnerAcrossReloads() {
        val author = """"core":{"user_results":{"result":{"rest_id":"7","core":{"name":"Sam Lee","screen_name":"sam"}}}}"""
        val photo = """{"type":"photo","media_url_https":"https://pbs.twimg.com/media/repeat.jpg"}"""
        val reply = """{"display_type":"SelfThread","tweet_results":{"result":{
            "rest_id":"21",$author,"legacy":{"full_text":"Next","in_reply_to_status_id_str":"20",
                "created_at":"2024-01-01T00:01:00.000Z"},
            "media_entities2":[$photo,$photo]
        }}}"""
        val html = """
            <script type="application/json">{"items":[
                {"display_type":"SelfThread","tweet_results":{"result":{
                    "rest_id":"20",$author,"legacy":{"full_text":"Intro https://t.co/ref",
                        "created_at":"Mon Jan 01 08:00:00 +0800 2024",
                        "entities":{"urls":[{"url":"https://t.co/ref","expanded_url":"https://x.com/case/status/19"}]}},
                    "quoted_status_result":{"result":{"tweet":{
                        "rest_id":"19","user":{"screen_name":"case"},
                        "legacy":{"full_text":"A &amp; B","created_at":"2023-12-31T23:59:00Z"},
                        "media_entities2":[{"type":"photo","media_url_https":"https://pbs.twimg.com/media/quoted.jpg"}]
                    }}},
                    "media_entities2":[$photo],
                    "article":{"rest_id":"81","title":"Article",
                      "cover_media":{"media_info":{"original_img_url":"https://pbs.twimg.com/media/repeat.jpg"}},
                      "content_state":{"blocks":[{"text":"Body"},{"type":"atomic","entity_ranges":[{"key":0}]}],
                        "entity_map":[{"key":"0","value":{"type":"MEDIA","data":{"media_items":[{"media_id":"12"}]}}}]},
                      "media_entities":[{"media_id":"12","media_info":{"original_img_url":"https://pbs.twimg.com/media/repeat.jpg"}}]}
                }}},
                $reply,$reply
            ]}</script>
        """.trimIndent()
        fun load() = requireNotNull(parseXPost(html, "https://x.com/i/status/20", "20")).toSocialPost()
        val post = load()
        assertEquals(listOf("20", "21"), post.entries.map(PostEntry::id))
        assertEquals(post.entries, load().entries)
        assertEquals(listOf("https://x.com/i/status/20", "https://x.com/i/status/21"), post.entries.map(PostEntry::sourceUrl))
        assertEquals(listOf(null, "20"), post.entries.map(PostEntry::replyTo))
        assertEquals(listOf("Sam Lee (@sam)", "Sam Lee (@sam)"), post.entries.map(PostEntry::author))
        assertEquals(listOf("2024-01-01T00:00:00Z", "2024-01-01T00:01:00Z"), post.entries.map(PostEntry::publishedAt))
        val (root, next) = post.entries
        assertEquals("Intro", root.text)
        assertEquals("Next", next.text)
        assertEquals(PostQuote("https://x.com/i/status/19", "A & B", "@case", "2023-12-31T23:59:00Z"), root.quote)
        assertNull(next.quote)
        assertEquals("https://x.com/i/article/81", root.article?.sourceUrl)
        assertEquals(1, root.media.size)
        assertEquals(2, root.articleMedia.size)
        assertEquals(2, next.media.size)
        assertEquals(List(5) { "https://pbs.twimg.com/media/repeat?format=jpg&name=orig" }, post.media.map(PostMedia::url))
        val selection = post.mediaSelection(intArrayOf(3))
        assertEquals(listOf(true, true, true, false, true), load().selectedAttachments(selection))
    }

    @Test fun xStopsBeforeUnavailableSelfRepliesAndKeepsTheReadablePrefix() {
        val author = """"provider":"twitter","author":{"id":"7"}"""
        val payload = requireNotNull(postJsonObject("""
            {"code":200,"status":{"type":"status",$author,"id":"20","text":"Start","media":{}},
             "thread":[
                {"type":"status",$author,"id":"21","replying_to":{"status":"20"},"text":"Read","media":{}},
                {"type":"tombstone",$author,"id":"22","replying_to":{"status":"21"},"reason":"deleted"},
                {"type":"status",$author,"id":"23","replying_to":{"status":"22"},"text":"Unread","media":{}}
             ]}
        """))
        val post = requireNotNull(parseFxTwitterPost(payload, "20")).toSocialPost()
        assertTrue(post.threadInterrupted)
        assertEquals(listOf("20", "21"), post.entries.map(PostEntry::id))
        assertEquals("Start\n\nRead", post.text)
    }

    @Test fun xOnlySignalsMissingParentsInTheSharedConversation() {
        fun load(conversation: String): SocialPost {
            val html = """
                <script type="application/json">{"items":[
                    {"rest_id":"20","legacy":{"user_id_str":"7","full_text":"Start"}},
                    {"display_type":"SelfThread","tweet_results":{"result":{
                        "rest_id":"23","legacy":{"user_id_str":"7","conversation_id_str":"$conversation",
                            "in_reply_to_status_id_str":"22","full_text":"Disconnected"}
                    }}}
                ]}</script>
            """
            return requireNotNull(parseXPost(html, "https://x.com/i/status/20", "20")).toSocialPost()
        }
        val cut = load("20")
        assertTrue(cut.threadInterrupted)
        assertEquals("Start", cut.entries.single().text)
        assertFalse(load("10").threadInterrupted)
    }
}
