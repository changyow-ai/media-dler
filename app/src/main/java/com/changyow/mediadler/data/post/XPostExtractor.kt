package com.changyow.mediadler.data.post

import com.changyow.mediadler.data.web.SitePageClient
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

internal class XPostExtractor(
    private val pages: SitePageClient = SitePageClient(maxChars = 4 * 1024 * 1024),
    private val fetchInfo: PostInfoReader? = null,
) : PostExtractor {
    override suspend fun extract(url: String): SocialPost {
        val id = requireNotNull(xPostId(url)) { "無法辨識 X 貼文連結" }
        val source = "https://x.com/i/status/$id"
        val webpage = recoverPostExtraction {
            val page = pages.read(source, "X", "media-dler Android", allowed = { xPostId(it) == id })
            parseXPost(page.html, source, id)
        }
        if (webpage?.complete == true) return webpage.post

        val embed = recoverPostExtraction {
            val endpoint = "https://cdn.syndication.twimg.com/tweet-result?id=$id&lang=en&token=${xEmbedToken(id)}"
            val page = pages.read(
                endpoint, "X", POST_BROWSER_AGENT, allowed = { it == endpoint },
                referer = "https://platform.twitter.com/", accept = "application/json",
            )
            postJsonObject(page.html)?.let { parseXPostObject(it, source, id) }
        }
        if (webpage == null && embed?.complete == true) return embed.post

        val posts = listOfNotNull(webpage, embed)
        val fullText = posts.firstNotNullOfOrNull { post -> post.post.text.takeIf { it.isNotBlank() && !post.textTruncated } }
        val bestText = fullText ?: posts.maxByOrNull { it.post.text.length }?.post?.text.orEmpty()
        val bestMedia = posts.maxByOrNull { it.post.media.size }?.post?.media.orEmpty()
        val expected = maxOf(webpage?.expectedMedia ?: 0, embed?.expectedMedia ?: 0)
        val needsFallback = (bestText.isBlank() && bestMedia.isEmpty()) || bestMedia.size < expected ||
            (fullText == null && posts.any(ParsedXPost::textTruncated))
        val fallback = if (needsFallback) readYtDlpPost(fetchInfo, source) else null
        val text = fallback?.text?.takeIf { fullText == null && it.length > bestText.length } ?: bestText
        val result = SocialPost(
            sourceUrl = source,
            text = text,
            author = webpage?.post?.author ?: embed?.post?.author ?: fallback?.author,
            media = fallback?.media?.takeIf { it.size > bestMedia.size } ?: bestMedia,
        )
        check((result.text.isNotBlank() || result.media.isNotEmpty()) && result.media.size >= expected) {
            "無法取得 X 貼文的完整內容或附件。請確認貼文可公開瀏覽後再試。"
        }
        return result
    }

    companion object {
        fun isSupported(url: String): Boolean = xPostId(url) != null
    }
}

internal data class ParsedXPost(val post: SocialPost, val expectedMedia: Int, val textTruncated: Boolean) {
    val complete: Boolean get() = !textTruncated && post.media.size >= expectedMedia
}

private val xPostPath = Regex("""^/(?:[a-z0-9_]+|i/web)/status/([0-9]{1,20})(?:/(?:photo|video)/[0-9]+)?/?$""", RegexOption.IGNORE_CASE)
private val xHosts = setOf("x.com", "www.x.com", "mobile.x.com", "twitter.com", "www.twitter.com", "mobile.twitter.com", "m.twitter.com")
private val xPayload = Regex("""(?:\bvalue|"value")\s*:\s*("(?:[^"\\]++|\\.)*+")""")
private val javascriptHex = Regex("""\\\\|\\x([0-9a-fA-F]{2})""")

private fun xPostId(url: String): String? {
    val secure = if (url.startsWith("http://", ignoreCase = true)) "https://${url.substring(7)}" else url
    val uri = postHttpsUri(secure)?.takeIf { it.host.lowercase() in xHosts } ?: return null
    return xPostPath.matchEntire(uri.path)?.groupValues?.get(1)
}

internal fun parseXPost(html: String, source: String, id: String): ParsedXPost? {
    val encoded = xPayload.findAll(html).mapNotNull { match ->
        val literal = javascriptHex.replace(match.groupValues[1]) { escape ->
            escape.groups[1]?.value?.let { "\\u00$it" } ?: escape.value
        }
        val json = runCatching { Json.parseToJsonElement(literal) as? JsonPrimitive }.getOrNull()?.contentOrNull
        json?.let(::postJsonObject)
    }
    return (postJsonScripts(html) + encoded)
        .flatMap(::postNestedObjects)
        .firstNotNullOfOrNull { parseXPostObject(it, source, id) }
}

internal fun parseXPostObject(tweet: JsonObject, source: String, id: String): ParsedXPost? {
    val actualId = tweet.postString("rest_id") ?: tweet.postString("id_str")
    if (actualId != id) return null
    val details = tweet.postObject("details") ?: tweet.postObject("legacy") ?: tweet
    val note = tweet.postObject("note_tweet")?.let { node ->
        (node.postObject("result") ?: node).postObject("note_tweet_results")?.postObject("result")
    }
    val article = tweet.postObject("article")?.postObject("article_results")?.postObject("result")
    val articleBody = article?.let(::xArticleText)
    val noteBody = note?.postString("text")
    val shortText = details.postString("full_text") ?: details.postString("text")
    val visibleText = shortText?.let { xVisibleText(it, details) }
    val body = articleBody ?: noteBody ?: visibleText.orEmpty()
    val entities = when {
        noteBody != null -> note?.postObject("entity_set")?.postArray("urls").orEmpty()
        else -> details.postObject("entities")?.postArray("urls").orEmpty() + details.postArray("url_entities")
    }
    val text = entities.fold(body) { current, entry ->
        val entity = entry as? JsonObject ?: return@fold current
        val short = entity.postString("url")?.takeIf(String::isNotEmpty)
        val expanded = entity.postString("expanded_url")
        if (short != null && expanded?.startsWith("http") == true) current.replace(short, expanded) else current
    }

    val graphMedia = tweet.postArray("media_entities2").mapNotNull { entry ->
        val container = entry as? JsonObject ?: return@mapNotNull null
        container.postObject("media_entity") ?: container.postObject("media") ?: container
    }
    val native = graphMedia.ifEmpty {
        details.postObject("extended_entities")?.postArray("media").orEmpty().filterIsInstance<JsonObject>()
    }.ifEmpty {
        tweet.postArray("mediaDetails").filterIsInstance<JsonObject>()
    }.ifEmpty {
        details.postObject("entities")?.postArray("media").orEmpty().filterIsInstance<JsonObject>()
    }
    val media = native.mapNotNull(::xNativeMedia).ifEmpty {
        val photos = tweet.postArray("photos").filterIsInstance<JsonObject>().mapNotNull { photo ->
            xPhoto(photo.postString("url"))
        }
        val video = tweet.postObject("video")?.let(::xVideo)
        photos + listOfNotNull(video)
    }
    val articleMedia = article?.let(::xArticleMedia).orEmpty()
    val attachments = (media + articleMedia).distinctBy(PostMedia::url)
    val author = tweet.postObject("core")?.postObject("user_results")?.postObject("result")
    val user = author?.postObject("core") ?: author?.postObject("legacy") ?: tweet.postObject("user")
    val mediaCount = if (native.isNotEmpty()) native.size else
        tweet.postArray("photos").size + if (tweet.postObject("video") != null) 1 else 0
    if (text.isBlank() && attachments.isEmpty() && mediaCount == 0) return null
    return ParsedXPost(
        post = SocialPost(
            sourceUrl = source,
            text = unescapePostHtml(text),
            author = postAuthor(user?.postString("name"), user?.postString("screen_name")),
            media = attachments,
        ),
        expectedMedia = mediaCount + attachments.size - media.distinctBy(PostMedia::url).size,
        textTruncated = (article != null && articleBody == null) ||
            (noteBody == null && (note?.postString("is_expandable") == "true" || details.postString("truncated") == "true")),
    )
}

private fun xArticleText(article: JsonObject): String? {
    val blocks = article.postObject("content_state")?.postArray("blocks").orEmpty()
        .mapNotNull { (it as? JsonObject)?.postString("text") }
    val text = blocks.joinToString("\n\n").ifBlank { article.postString("plain_text").orEmpty() }
    if (text.isBlank()) return null
    return listOfNotNull(article.postString("title")?.takeIf(String::isNotBlank), text).joinToString("\n\n")
}

private fun xArticleMedia(article: JsonObject): List<PostMedia> {
    val entities = article.postArray("media_entities") + article.postArray("media_entities_results") +
        listOfNotNull(article.postObject("cover_media_results"))
    return entities.filterIsInstance<JsonObject>().mapNotNull { entity ->
        val result = entity.postObject("result") ?: entity
        val info = result.postObject("media_info") ?: result
        xVideo(info) ?: xPhoto(info.postString("original_img_url") ?: info.postString("media_url_https"))
    }
}

private fun xVisibleText(text: String, details: JsonObject): String {
    val range = details.postArray("display_text_range")
    if (range.size != 2) return text
    val start = (range[0] as? JsonPrimitive)?.contentOrNull?.toIntOrNull() ?: return text
    val end = (range[1] as? JsonPrimitive)?.contentOrNull?.toIntOrNull() ?: return text
    if (start < 0 || end < start || end > text.codePointCount(0, text.length)) return text
    return text.substring(text.offsetByCodePoints(0, start), text.offsetByCodePoints(0, end))
}

private fun xNativeMedia(node: JsonObject): PostMedia? = when (node.postString("type")) {
    "photo" -> xPhoto(node.postString("media_url_https") ?: node.postString("url"))
    "video", "animated_gif" -> xVideo(node.postObject("video_info") ?: node)
        ?.copy(thumbnailUrl = node.postString("media_url_https"))
    else -> null
}

private fun xPhoto(url: String?): PostMedia? {
    val uri = url?.let(::postHttpsUri)?.takeIf { it.host.equals("pbs.twimg.com", true) && it.path.startsWith("/media/") }
        ?: return null
    val format = uri.query.orEmpty().split('&').firstOrNull { it.startsWith("format=") }?.substringAfter('=')
        ?: uri.path.substringAfterLast('.', "")
    val mime = when (format.lowercase()) {
        "jpg", "jpeg" -> "image/jpeg"
        "png", "webp", "gif" -> "image/${format.lowercase()}"
        else -> null
    }
    val path = if (mime != null) uri.rawPath.substringBeforeLast('.', uri.rawPath) else uri.rawPath
    val query = if (mime != null) "format=${format.lowercase()}&name=orig" else "name=orig"
    return PostMedia("https://pbs.twimg.com$path?$query", PostMediaKind.IMAGE, mimeType = mime)
}

private fun xVideo(node: JsonObject): PostMedia? {
    val variants = node.postArray("variants").filterIsInstance<JsonObject>().mapNotNull { variant ->
        val url = variant.postString("url") ?: variant.postString("src") ?: return@mapNotNull null
        val uri = postHttpsUri(url)?.takeIf { it.host.equals("video.twimg.com", true) } ?: return@mapNotNull null
        val bitrate = variant.postString("bitrate")?.toLongOrNull() ?: 0L
        Triple(url, uri.path, bitrate)
    }
    val direct = variants.filter { it.second.endsWith(".mp4", true) }.maxByOrNull { it.third }
    if (direct != null) return PostMedia(direct.first, PostMediaKind.VIDEO, mimeType = "video/mp4")
    val hls = variants.firstOrNull { it.second.endsWith(".m3u8", true) }
    return hls?.let { PostMedia(it.first, PostMediaKind.VIDEO, downloadWithYtDlp = true) }
}

/** The public embed uses the post ID converted to a compact, deterministic token. */
internal fun xEmbedToken(id: String): String {
    val value = id.toDouble() / 1e15 * Math.PI
    var integer = value.toLong()
    var fraction = value - integer
    var precision = Math.ulp(value) / 2
    val digits = mutableListOf<Int>()
    while (fraction > 0 && fraction >= precision) {
        fraction *= 36
        precision *= 36
        val digit = fraction.toInt()
        digits.add(digit)
        fraction -= digit
        if ((fraction > 0.5 || fraction == 0.5 && digit % 2 != 0) && fraction + precision > 1) {
            while (digits.lastOrNull() == 35) digits.removeAt(digits.lastIndex)
            if (digits.isEmpty()) integer++ else digits[digits.lastIndex]++
            break
        }
    }
    val fractionalDigits = digits.joinToString("") { it.toString(36) }
    return (integer.toString(36) + fractionalDigits).replace("0", "")
}
