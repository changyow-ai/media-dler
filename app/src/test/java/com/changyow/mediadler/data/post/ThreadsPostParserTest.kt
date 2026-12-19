package com.changyow.mediadler.data.post

import org.junit.Assert.assertEquals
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
                  "direct_replies":{"edges":[{"node":{"posts":{"edges":[
                    {"node":{"pk":"3","user":{"id":"100"},"caption":{"text":"Third"},
                      "text_post_app_info":{"reply_to_post_id":"2"}}},
                    {"node":{"pk":"4","user":{"id":"200","username":"sample"},"caption":{"text":"Other author"},
                      "text_post_app_info":{"reply_to_post_id":"1"}}}
                  ]}}}]}
                }
              }}},
              {"pk":"5","user":{"id":"100","username":"sample"},"caption":{"text":"Unscoped"},
                "text_post_app_info":{"reply_to_post_id":"1"}}
            ]}</script>
        """.trimIndent()

        val result = requireNotNull(parseThreadsPost(html, source))
        assertEquals("First\n\nSecond\n\nThird", result.post.text)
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
                "text_post_app_info":{"reply_to_post_id":"1"}},
              {"pk":"3","user":{"username":"sample"},"caption":{"text":"Other thread"},
                "text_post_app_info":{"reply_to_post_id":"10"}}
            ]}</script>
        """.trimIndent()

        val result = requireNotNull(parseThreadsPost(html, source))
        assertEquals("First\n\nSecond", result.post.text)
    }
}
