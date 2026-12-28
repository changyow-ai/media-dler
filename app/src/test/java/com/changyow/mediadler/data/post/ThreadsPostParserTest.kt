package com.changyow.mediadler.data.post

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ThreadsPostParserTest {
    private val source = "https://www.threads.com/@sample/post/Target"

    @Test fun prefersTheWrappedMediaRecordEvenWhenItsAuthorObjectIsMissing() {
        val html = """
            <script type="application/json" data-sjs>{"require":[
              {"code":"Target","user":{"username":"suggestion"},"caption":{"text":"Wrong"}},
              {"__bbox":{"result":{"data":{"media":{
                "code":"Target","caption":{"text":"Original post"},"media_type":1,
                "image_versions2":{"candidates":[
                  {"url":"https://scontent.cdninstagram.com/photo.jpg","width":900,"height":600}
                ]}
              }}}}}
            ]}</script>
        """.trimIndent()

        val result = requireNotNull(parseThreadsPost(html, source))
        assertEquals("Original post", result.post.text)
        assertEquals("@sample", result.post.author)
        assertEquals("https://scontent.cdninstagram.com/photo.jpg", result.post.media.single().url)
        assertEquals(1, result.expectedMedia)
        val entry = result.post.entries.single()
        assertEquals("Target", entry.id)
        assertEquals(source, entry.sourceUrl)
        assertNull(entry.publishedAt)
        assertEquals(result.post.media, entry.media)
        assertFalse(result.post.threadInterrupted)
    }

    @Test fun preservesTheSourceAndSelectionOfEachOccurrenceAcrossReloads() {
        val photo = "https://scontent.cdninstagram.com/photo.jpg"
        val video = "https://video.fbcdn.net/clip.mp4"
        val html = """
            <script type="application/json" data-sjs>{"data":{"media":{
              "pk":"101_100","code":"Target","taken_at":1704067200,"user":{"id":"100","username":"sample"},
              "caption":{"text":"First"},"image_versions2":{"candidates":[{"url":"$photo"}]},
              "text_post_app_info":{"self_thread":{"posts":{"edges":[{"node":{
                "id":"102_100","code":"Next","taken_at":"1704067260",
                "user":{"id":"100","username":"new_handle","full_name":"Author"},
                "caption":{"text":"Second"},"carousel_media":[
                  {"video_versions":[{"url":"$video"}]},{"image_versions2":{"candidates":[{"url":"$photo"}]}}
                ],
                "text_post_app_info":{"reply_to_post_id":"101_100","share_info":{"quoted_post":{
                  "code":"Quote","taken_at":1703980800,"user":{"username":"writer"},
                  "caption":{"text":"Separate quote"},"image_versions2":{"candidates":[{"url":"$photo"}]}
                }}}
              }}]}}}
            }}}</script>
        """.trimIndent()

        val result = requireNotNull(parseThreadsPost(html, source))
        val (root, reply) = result.post.entries
        assertEquals(listOf("101", "102"), result.post.entries.map { it.id })
        assertEquals("2024-01-01T00:00:00Z", root.publishedAt)
        assertEquals("2024-01-01T00:01:00Z", reply.publishedAt)
        assertEquals("101", reply.replyTo)
        assertEquals("Author (@new_handle)", reply.author)
        assertEquals("https://www.threads.com/@new_handle/post/Next", reply.sourceUrl)
        assertEquals("First\n\nSecond", result.post.text)
        assertEquals(
            PostQuote("https://www.threads.com/@writer/post/Quote", "Separate quote", "@writer", "2023-12-31T00:00:00Z"),
            reply.quote,
        )
        assertEquals(3, result.expectedMedia)
        assertEquals(listOf(photo, video, photo), result.post.media.map { it.url })
        val selection = result.post.mediaSelection(intArrayOf(0))
        val reloaded = requireNotNull(parseThreadsPost(html, source)).post
        assertEquals(listOf("101", "102"), reloaded.entries.map { it.id })
        assertEquals(listOf(false, true, true), reloaded.selectedAttachments(selection))
        val selected = reloaded.withMediaSelection(selection)
        assertTrue(selected.entries.first().media.isEmpty())
        assertEquals(listOf(video, photo), selected.entries.last().media.map { it.url })
    }

    @Test fun unavailableMissingOrEmptyContinuationCutsOffItsDescendants() {
        val unavailable = """
            {"node":{"pk":"3","user":{"id":"100"},"caption":{"text":"Hidden"},
              "text_post_app_info":{"reply_to_post_id":"2","is_post_unavailable":true}}},
        """.trimIndent()
        val empty = """
            {"node":{"pk":"3","user":{"id":"100"},"text_post_app_info":{"reply_to_post_id":"2"}}},
        """.trimIndent()
        for (middle in listOf(unavailable, "", empty)) {
            val html = """
                <script type="application/json">{"data":{"media":{
                  "code":"Target","pk":"1","user":{"id":"100"},"caption":{"text":"First"},
                  "text_post_app_info":{"self_thread":{"posts":{"edges":[
                    {"node":{"pk":"2","user":{"id":"100"},"caption":{"text":"Second"},
                      "text_post_app_info":{"reply_to_post_id":"1"}}},
                    $middle
                    {"node":{"pk":"4","user":{"id":"100"},"caption":{"text":"After gap"},
                      "text_post_app_info":{"reply_to_post_id":"3"}}}
                  ]}}}
                }}}</script>
            """.trimIndent()

            val post = requireNotNull(parseThreadsPost(html, source)).post
            assertTrue(middle, post.threadInterrupted)
            assertEquals("First\n\nSecond", post.text)
            assertEquals("2", post.entries.last().id)
            assertNull(post.entries.last().sourceUrl)
            assertNull(post.entries.last().publishedAt)
        }
    }

    @Test fun earlierAncestorsAndRepliesToOtherUsersAreOutsideTheReadBoundary() {
        val html = """
            <script type="application/json">{"data":{"media":{
              "code":"Target","pk":"3","user":{"id":"100"},"caption":{"text":"Shared"},
              "text_post_app_info":{"reply_to_post_id":"2","self_thread":{"posts":{"edges":[
                {"node":{"pk":"2","user":{"id":"100"},"caption":{"text":"Parent"},
                  "text_post_app_info":{"reply_to_post_id":"1"}}},
                {"node":{"pk":"4","user":{"id":"200"},"caption":{"text":"Comment"},
                  "text_post_app_info":{"reply_to_post_id":"3"}}},
                {"node":{"pk":"5","user":{"id":"100"},"caption":{"text":"Response to comment"},
                  "text_post_app_info":{"reply_to_post_id":"4"}}}
              ]}}}
            }}}</script>
        """.trimIndent()

        val post = requireNotNull(parseThreadsPost(html, source)).post
        assertEquals("Shared", post.entries.single().text)
        assertEquals("2", post.entries.single().replyTo)
        assertFalse(post.threadInterrupted)
    }

    @Test fun malformedNativeIdsCannotBecomeReaderIdentifiers() {
        val html = """
            <script type="application/json">{"data":{"media":{
              "code":"Target","pk":"bad]","id":"_100","user":{"id":"100"},"caption":{"text":"Shared"},
              "text_post_app_info":{"reply_to_post_id":"bad]"}
            }}}</script>
        """.trimIndent()
        val entry = requireNotNull(parseThreadsPost(html, source)).post.entries.single()
        assertEquals("Target", entry.id)
        assertNull(entry.replyTo)
        assertNull(parseThreadsPost(html.replace("Target", "bad]"), source.replace("Target", "bad]")))
    }

    @Test fun unreadSelfThreadPageMarksTheLastVisibleEntry() {
        val html = """
            <script type="application/json">{"data":{"media":{
              "code":"Target","pk":"1","user":{"id":"100"},"caption":{"text":"First"},
              "text_post_app_info":{"self_thread":{"posts":{"edges":[],"page_info":{"has_next_page":true}}}}
            }}}</script>
        """.trimIndent()

        val post = requireNotNull(parseThreadsPost(html, source)).post
        assertTrue(post.threadInterrupted)
        assertEquals("First", post.entries.single().text)
    }

    @Test fun embedCompletesOnlyTheMatchingEntryAndKeepsItsIdentity() {
        val main = """
            <script type="application/json">{"posts":[
              {"code":"Target","pk":"1","user":{"id":"100"},"media_type":1},
              {"pk":"2","user":{"id":"100"},"caption":{"text":"Second"},
                "image_versions2":{"candidates":[{"url":"https://scontent.cdninstagram.com/second.jpg"}]},
                "text_post_app_info":{"reply_to_post_id":"1"}}
            ]}</script>
        """.trimIndent()
        val embed = """
            <script type="application/json">{"data":{"media":{
              "code":"Target","taken_at":1704067200,"media_type":1
            }}}</script>
            <div class="OuterContainerFull">
              <span class="PostTextBody">First</span>
              <img src="https://scontent.cdninstagram.com/first.jpg">
            </div>
        """.trimIndent()

        val result = requireNotNull(parseThreadsPost(main, source)).withEmbed(parseThreadsEmbed(embed, source))
        assertEquals(2, result.expectedMedia)
        assertEquals(listOf("1", "2"), result.post.entries.map { it.id })
        assertEquals("2024-01-01T00:00:00Z", result.post.entries.first().publishedAt)
        assertEquals("First\n\nSecond", result.post.text)
        val files = result.post.entries.map { it.media.single().url.substringAfterLast('/') }
        assertEquals(listOf("first.jpg", "second.jpg"), files)
        assertEquals(result.post.entries.flatMap { it.media }, result.post.media)
    }

    @Test fun embedCanSupplyTheNativeRootAndItsVerifiedContinuationAndCutoff() {
        val main = """
            <script type="application/json">{"data":{"media":{
              "code":"Target","caption":{"text":"First"},"media_type":1
            }}}</script>
        """.trimIndent()
        val embed = """
            <script type="application/json">{"data":{"media":{
              "code":"Target","pk":"1","user":{"id":"100","full_name":"Writer","username":"sample"},
              "image_versions2":{"candidates":[{"url":"https://scontent.cdninstagram.com/photo.jpg"}]},
              "text_post_app_info":{"self_thread":{"posts":{"page_info":{"has_next_page":true},"edges":[
                {"node":{"pk":"2","code":"Next","user":{"id":"100"},"caption":{"text":"Second"},
                  "text_post_app_info":{"reply_to_post_id":"1"}}}
              ]}}}
            }}}</script>
        """.trimIndent()

        val result = requireNotNull(parseThreadsPost(main, source)).withEmbed(parseThreadsEmbed(embed, source))
        assertTrue(result.complete)
        assertEquals(listOf("1", "2"), result.post.entries.map { it.id })
        assertEquals("Writer (@sample)", result.post.author)
        assertEquals("First\n\nSecond", result.post.text)
        assertEquals("1", result.post.entries.last().replyTo)
        assertEquals("https://www.threads.com/@sample/post/Next", result.post.entries.last().sourceUrl)
        assertTrue(result.post.threadInterrupted)
    }

    @Test fun followsOnlyScopedRepliesFromTheSameAccount() {
        val html = """
            <script type="application/json">{"records":[
              {"data":{"media":{
                "code":"Target","pk":"1_100","user":{"id":"100","username":"sample"},
                "caption":{"text":"First"},"text_post_app_info":{
                  "self_thread":{"posts":{"edges":[{"node":{
                    "pk":"2","user":{"id":"100","username":"new_handle"},"caption":{"text":"Second"},
                    "text_post_app_info":{"reply_to_post_id":"1"}
                  }}]}},
                  "direct_replies":{"page_info":{"has_next_page":true},"edges":[{"node":{"posts":{"edges":[
                    {"node":{"pk":"3","user":{"id":"100"},"caption":{"text":"Third"},
                      "text_post_app_info":{"reply_to_post_id":"2"}}},
                    {"node":{"pk":"4","user":{"id":"200","username":"sample"},"caption":{"text":"Other author"},
                      "text_post_app_info":{"reply_to_post_id":"1"}}},
                    {"node":{"pk":"6","user":{"id":"200"},
                      "text_post_app_info":{"reply_to_post_id":"1","is_post_unavailable":true}}}
                  ]}}}]}
                }
              }}},
              {"pk":"5","user":{"id":"100","username":"sample"},"caption":{"text":"Unscoped"},
                "text_post_app_info":{"reply_to_post_id":"1"}}
            ]}</script>
        """.trimIndent()

        val result = requireNotNull(parseThreadsPost(html, source))
        assertEquals("First\n\nSecond\n\nThird", result.post.text)
        assertFalse(result.post.threadInterrupted)
    }

    @Test fun preservesSplitSnippetTextAndLineBreaksInAnAuthorReply() {
        val html = """
            <script type="application/json">{"data":{"media":{
              "code":"Target","pk":"1","user":{"id":"100"},"caption":{"text":"主文"},
              "text_post_app_info":{"self_thread":{"posts":{"edges":[{"node":{
                "pk":"2","user":{"id":"100"},"caption":{"text":"組裝提示指令"},
                "text_post_app_info":{"reply_to_post_id":"1","snippet_attachment_info":{
                  "title":"Prompt","text_fragments":{"fragments":[
                    {"plaintext":"建立 "},{"plaintext":"3D 模型"},{"plaintext":"\n\n  保留縮排"}
                  ]}
                }}
              }}]}}}
            }}}</script>
        """.trimIndent()

        val result = requireNotNull(parseThreadsPost(html, source))
        assertEquals("主文\n\n組裝提示指令\n\nPrompt\n\n建立 3D 模型\n\n  保留縮排", result.post.text)
        assertEquals(0, result.expectedMedia)
    }

    @Test fun walksParentLinksWhenThePageDoesNotExposeReplyConnections() {
        val html = """
            <script type="application/json">{"posts":[
              {"code":"Target","pk":"1","user":{"username":"sample"},"caption":{"text":"First"}},
              {"pk":"2","user":{"username":"sample"},"caption":{"text":"Second"},
                "text_post_app_info":{"reply_to_post_id":"1","share_info":{"quoted_post":{
                  "pk":"4","user":{"username":"sample"},"caption":{"text":"Quoted reply"},
                  "text_post_app_info":{"reply_to_post_id":"1"}
                }}}},
              {"pk":"3","user":{"username":"sample"},"caption":{"text":"Other thread"},
                "text_post_app_info":{"reply_to_post_id":"10"}}
            ]}</script>
        """.trimIndent()

        val result = requireNotNull(parseThreadsPost(html, source))
        assertEquals("First\n\nSecond", result.post.text)
        assertEquals("Quoted reply", result.post.entries.last().quote?.text)
        assertFalse(result.post.threadInterrupted)
    }
}
