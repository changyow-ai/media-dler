package com.changyow.mediadler.data.post

import java.util.Base64
import kotlinx.serialization.json.JsonObject

internal data class ParsedXArticle(val document: PostArticle, val media: List<PostMedia>)

internal fun xArticleResult(tweet: JsonObject): JsonObject? = tweet.postObject("article")?.let { article ->
    if ("article_results" in article) article.postObject("article_results")?.postObject("result")
    else article.takeIf { "rest_id" in it || "content_state" in it }
}

internal fun xRelayId(value: String?, type: String): String? = value?.let {
    runCatching { Base64.getDecoder().decode(it).toString(Charsets.UTF_8) }.getOrNull()
}?.takeIf { it.startsWith("$type:") }?.substringAfter(':')

internal fun parseXArticlePage(html: String, source: String, articleId: String?, statusId: String? = null): ParsedXArticle? =
    xPostPageObjects(html).firstNotNullOfOrNull { node ->
        val article = if (statusId == null) node else {
            if (node.postString("rest_id") != statusId) return@firstNotNullOfOrNull null
            xArticleResult(node) ?: return@firstNotNullOfOrNull null
        }
        val id = article.postString("rest_id") ?: xRelayId(article.postString("id"), "ArticleEntity")
        if (articleId != null && id != articleId) null else parseXArticle(article, source)
    }

internal fun parseXArticle(article: JsonObject, source: String): ParsedXArticle? {
    val title = article.postString("title")?.takeIf(String::isNotBlank) ?: return null
    val content = article.postObject("content_state") ?: article.postObject("content") ?: return null
    val blocks = content.postArray("blocks").filterIsInstance<JsonObject>()
    if (blocks.isEmpty()) return null

    val entities = content.articleObjects("entity_map", "entityMap").mapNotNull { entry ->
        val key = entry.postString("key") ?: return@mapNotNull null
        entry.postObject("value")?.let { key to it }
    }.toMap()
    val mediaById = (article.postArray("media_entities") + article.postArray("media_entities_results"))
        .filterIsInstance<JsonObject>().mapNotNull { entry ->
            val media = entry.postObject("result") ?: entry
            val id = media.postString("media_id") ?: return@mapNotNull null
            xArticleMedia(media)?.let { id to it }
        }.toMap()
    val cover = (article.postObject("cover_media_results")?.postObject("result") ?: article.postObject("cover_media"))
        ?.let(::xArticleMedia)
    val attachments = linkedMapOf<String, PostMedia>()
    val markdown = buildList {
        if (cover != null) {
            attachments[cover.url] = cover
            add(PostArticleBlock.Media(cover.url))
        }
        for (block in blocks) {
            val ranges = block.articleObjects("entity_ranges", "entityRanges")
            if (block.postString("type") == "atomic") {
                for (range in ranges) {
                    val entity = entities[range.postString("key")] ?: continue
                    val data = entity.postObject("data")
                    when (entity.postString("type")) {
                        "MEDIA" -> {
                            val items = data?.articleObjects("media_items", "mediaItems").orEmpty()
                            if (items.isEmpty()) return null
                            for (item in items) {
                                val id = item.postString("media_id") ?: item.postString("mediaId")
                                val media = mediaById[id] ?: return null
                                attachments[media.url] = media
                                add(PostArticleBlock.Media(media.url))
                            }
                        }
                        "DIVIDER" -> add(PostArticleBlock.Text("---"))
                        "MARKDOWN" -> data?.postString("markdown")?.takeIf(String::isNotBlank)?.let {
                            add(PostArticleBlock.Text(it))
                        }
                        "TWEET" -> (data?.postString("tweet_id") ?: data?.postString("tweetId"))?.takeIf(xId::matches)?.let {
                            add(PostArticleBlock.Text("[X 貼文](https://x.com/i/status/$it)"))
                        }
                    }
                }
                continue
            }
            val text = block.postString("text")?.takeIf(String::isNotBlank) ?: continue
            val prefix = when (block.postString("type")) {
                "header-one", "header-two" -> "## "
                "header-three" -> "### "
                "blockquote" -> "> "
                "ordered-list-item" -> "1. "
                "unordered-list-item" -> "- "
                else -> ""
            }
            val body = buildString {
                var start = 0
                for (range in ranges.sortedBy { it.postString("offset")?.toIntOrNull() }) {
                    val offset = range.postString("offset")?.toIntOrNull() ?: continue
                    if (offset !in start until text.length) continue
                    val length = range.postString("length")?.toIntOrNull() ?: continue
                    if (length !in 1..text.length - offset) continue
                    val entity = entities[range.postString("key")]?.takeIf { it.postString("type") == "LINK" }
                    val url = entity?.postObject("data")?.postString("url")?.takeIf(::isWebLink) ?: continue
                    append(text.substring(start, offset).asArticleMarkdown())
                    start = offset + length
                    append("[${text.substring(offset, start).asArticleMarkdown()}](<$url>)")
                }
                append(text.substring(start).asArticleMarkdown())
            }
            add(PostArticleBlock.Text(prefix + body))
        }
    }
    if (markdown.isEmpty() || cover != null && markdown.size == 1) return null
    return ParsedXArticle(PostArticle(source, title, markdown), attachments.values.toList())
}

private fun JsonObject.articleObjects(nativeKey: String, fxKey: String): List<JsonObject> =
    postArray(nativeKey).ifEmpty { postArray(fxKey) }.filterIsInstance<JsonObject>()

private fun xArticleMedia(media: JsonObject): PostMedia? {
    val info = media.postObject("media_info") ?: return null
    val url = info.postString("original_img_url") ?: info.postString("media_url_https")
    return xVideo(info.postObject("video_info") ?: info)?.copy(thumbnailUrl = url) ?: xPhoto(url)
}

private val articleMarkdownSpecial = Regex("""[\\`*_\[\]]""")

internal fun String.asArticleMarkdown(): String = replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
    .replace(articleMarkdownSpecial) { "\\${it.value}" }
