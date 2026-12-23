package com.changyow.mediadler.data.post

import com.changyow.mediadler.data.web.SitePageClient
import java.net.URI
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

internal class XPostExtractor(
    private val pages: SitePageClient = SitePageClient(maxChars = 4 * 1024 * 1024),
    private val fetchInfo: PostInfoReader? = null,
) : PostExtractor {
    override suspend fun extract(url: String): SocialPost {
        xStandaloneArticleId(url)?.let { id ->
            val source = "https://x.com/i/article/$id"
            val article = readArticle(source, id)
                ?: error("無法取得 X 文章全文。請改從發佈這篇文章的公開貼文分享連結。")
            return SocialPost(source, "", media = article.media, article = article.document)
        }
        val id = xArticlePostId(url) ?: requireNotNull(xPostId(url)) { "無法辨識 X 貼文連結" }
        val source = "https://x.com/i/status/$id"
        val webpage = recoverPostExtraction {
            suspend fun readStatus(target: String) =
                pages.read(target, "X", X_PAGE_AGENT, allowed = { xPostId(it) == id })

            val page = readStatus(source)
            val parsed = parseXPost(page.html, source, id) ?: run {
                if ("JavaScript is not available." !in page.html) return@recoverPostExtraction null
                parseXPost(readStatus(page.url).html, source, id) ?: return@recoverPostExtraction null
            }
            parsed.copy(handle = xPageUri(page.url)?.path?.split('/')?.getOrNull(1)
                ?.takeUnless { it == "i" } ?: parsed.handle)
        }
        if (webpage?.complete == true && xArticlePostId(url) == null) return webpage.post

        val embed = recoverPostExtraction {
            val endpoint = "https://cdn.syndication.twimg.com/tweet-result?id=$id&lang=en&token=${xEmbedToken(id)}"
            val page = pages.read(
                endpoint, "X", POST_BROWSER_AGENT, allowed = { it == endpoint },
                referer = "https://platform.twitter.com/", accept = "application/json",
            )
            postJsonObject(page.html)?.let { parseXPostObject(it, source, id) }
        }
        if (webpage == null && embed?.complete == true && xArticlePostId(url) == null) return embed.post

        val posts = listOfNotNull(webpage, embed)
        val articleExpected = xArticlePostId(url) != null || posts.any(ParsedXPost::articleExpected)
        val fullText = posts.firstNotNullOfOrNull { post -> post.root.text.takeIf { it.isNotBlank() && !post.textTruncated } }
        val bestText = fullText ?: posts.maxByOrNull { it.root.text.length }?.root?.text.orEmpty()
        val bestMedia = posts.maxByOrNull { it.root.media.size }?.root?.media.orEmpty()
        val expected = maxOf(webpage?.expectedMedia ?: 0, embed?.expectedMedia ?: 0)
        val needsText = (!articleExpected && bestText.isBlank() && bestMedia.isEmpty()) ||
            (fullText == null && posts.any(ParsedXPost::textTruncated))
        val fx = if (needsText && !articleExpected) {
            readFxTwitterPost(id)?.takeIf { it.text.length >= bestText.length }
        } else null
        val needsMedia = bestMedia.size < expected || fx?.hasMedia == true
        val fallback = if (needsMedia || (needsText && fx == null)) readYtDlpPost(fetchInfo, source) else null
        val text = fx?.text ?: fallback?.text?.takeIf { fullText == null && it.length > bestText.length } ?: bestText
        val link = posts.firstNotNullOfOrNull(ParsedXPost::articleLink)
        val article = posts.firstNotNullOfOrNull(ParsedXPost::article) ?: if (articleExpected) {
            val handle = posts.firstNotNullOfOrNull(ParsedXPost::handle)?.takeIf(xHandle::matches)
            val nativeArticleUrl = when {
                xArticlePostId(url) != null -> "https://x.com${requireNotNull(xPageUri(url)).path}"
                posts.any(ParsedXPost::nativeArticle) && handle != null -> "https://x.com/$handle/article/$id"
                else -> null
            }
            val full = nativeArticleUrl?.let { readArticle(it, link?.let(::xStandaloneArticleId)) }
                ?: link?.takeUnless { it == nativeArticleUrl }?.let { readArticle(it, xStandaloneArticleId(it)) }
            checkNotNull(full) { "無法取得 X 文章全文。請確認文章可公開瀏覽後再試。" }
        } else null
        val media = fallback?.media?.takeIf { it.size > bestMedia.size } ?: bestMedia
        val result = SocialPost(
            sourceUrl = source,
            text = text,
            author = webpage?.root?.author ?: embed?.root?.author ?: fx?.author ?: fallback?.author,
            media = (media + article?.media.orEmpty()).distinctBy(PostMedia::url),
            article = article?.document,
        )
        check((result.text.isNotBlank() || result.media.isNotEmpty() || result.article != null) && media.size >= expected) {
            "無法取得 X 貼文的完整內容或附件。請確認貼文可公開瀏覽後再試。"
        }
        return result.withXReplies(webpage?.replies.orEmpty())
    }

    private suspend fun readFxTwitterPost(id: String): FxTwitterPost? = recoverPostExtraction {
        val endpoint = "https://api.fxtwitter.com/2/status/$id"
        val page = pages.read(endpoint, "FxTwitter", X_PAGE_AGENT, allowed = { it == endpoint }, accept = "application/json")
        postJsonObject(page.html)?.let { parseFxTwitterPost(it, id) }
    }

    private suspend fun readArticle(url: String, articleId: String?): ParsedXArticle? = recoverPostExtraction {
        val statusId = xArticlePostId(url)
        val page = pages.read(url, "X", X_PAGE_AGENT, allowed = {
            (articleId != null && xStandaloneArticleId(it) == articleId) ||
                (xArticlePostId(it) != null && (statusId == null || xArticlePostId(it) == statusId))
        })
        parseXArticlePage(page.html, page.url, articleId ?: xStandaloneArticleId(page.url), statusId)
    }

    companion object {
        fun isSupported(url: String): Boolean =
            xPostId(url) != null || xArticlePostId(url) != null || xStandaloneArticleId(url) != null
    }
}

internal data class FxTwitterPost(val text: String, val author: String?, val hasMedia: Boolean)

internal fun parseFxTwitterPost(response: JsonObject, id: String): FxTwitterPost? {
    if (response["code"] != JsonPrimitive(200)) return null
    val status = response.postObject("status") ?: return null
    if (status.postString("type") != "status" || status.postString("provider") != "twitter" ||
        status.postString("id") != id || status.postObject("article") != null
    ) return null
    val text = (status["text"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        ?.takeIf(String::isNotBlank) ?: return null
    val author = status.postObject("author")
    val media = status.postObject("media") ?: return null
    return FxTwitterPost(
        text = text,
        author = postAuthor(author?.postString("name"), author?.postString("screen_name")),
        hasMedia = media.isNotEmpty() || status.postString("embed_card") == "player" ||
            status.postObject("quote")?.postObject("media")?.isNotEmpty() == true,
    )
}

internal data class ParsedXPost(
    val root: SocialPost,
    val expectedMedia: Int,
    val textTruncated: Boolean,
    val handle: String?,
    val nativeArticle: Boolean,
    val articleLink: String?,
    val article: ParsedXArticle?,
    val replies: List<SocialPost> = emptyList(),
) {
    val post: SocialPost get() = root.withXReplies(replies)
    val articleExpected: Boolean get() = nativeArticle || articleLink != null
    val complete: Boolean get() = !textTruncated && !articleExpected && root.media.size >= expectedMedia
}

private fun SocialPost.withXReplies(replies: List<SocialPost>): SocialPost {
    if (replies.isEmpty()) return this
    val posts = listOf(this) + replies
    return copy(
        text = posts.map(SocialPost::text).filter(String::isNotBlank).joinToString("\n\n"),
        media = posts.flatMap(SocialPost::media).distinctBy(PostMedia::url),
    )
}

private const val X_PAGE_AGENT = "media-dler Android"
private val xHandle = Regex("[a-zA-Z0-9_]{1,15}")
internal val xId = Regex("[0-9]{1,20}")
private val xPostPath = Regex("""^/(?:[a-z0-9_]+|i/web)/status/([0-9]{1,20})(?:/(?:photo|video)/[0-9]+)?/?$""", RegexOption.IGNORE_CASE)
private val xArticlePostPath = Regex("""^/(?!i/)[a-z0-9_]{1,15}/article/([0-9]{1,20})/?$""", RegexOption.IGNORE_CASE)
private val xStandaloneArticlePath = Regex("""^/i/article/([0-9]{1,20})/?$""", RegexOption.IGNORE_CASE)
private val xHosts = setOf("x.com", "www.x.com", "mobile.x.com", "twitter.com", "www.twitter.com", "mobile.twitter.com", "m.twitter.com")
private val xPayload = Regex("""(?:\bvalue|"value")\s*:\s*("(?:[^"\\]++|\\.)*+")""")
private val javascriptHex = Regex("""\\\\|\\x([0-9a-fA-F]{2})""")

private fun xPageUri(url: String): URI? {
    val secure = if (url.startsWith("http://", ignoreCase = true)) "https://${url.substring(7)}" else url
    return postHttpsUri(secure)?.takeIf { it.host.lowercase() in xHosts }
}

private fun xPostId(url: String): String? = xPageUri(url)?.path?.let(xPostPath::matchEntire)?.groupValues?.get(1)

private fun xArticlePostId(url: String): String? = xPageUri(url)?.path?.let(xArticlePostPath::matchEntire)?.groupValues?.get(1)

private fun xStandaloneArticleId(url: String): String? =
    xPageUri(url)?.path?.let(xStandaloneArticlePath::matchEntire)?.groupValues?.get(1)

internal fun xPostPageObjects(html: String): Sequence<JsonObject> {
    val encoded = xPayload.findAll(html).mapNotNull { match ->
        val literal = javascriptHex.replace(match.groupValues[1]) { escape ->
            escape.groups[1]?.value?.let { "\\u00$it" } ?: escape.value
        }
        val json = runCatching { Json.parseToJsonElement(literal) as? JsonPrimitive }.getOrNull()?.contentOrNull
        json?.let(::postJsonObject)
    }
    return (postJsonScripts(html) + encoded).flatMap(::postNestedObjects)
}

internal fun parseXPost(html: String, source: String, id: String): ParsedXPost? {
    var root: ParsedXPost? = null
    val thread = mutableMapOf<String, JsonObject>()
    for (node in xPostPageObjects(html)) {
        if (root == null) root = parseXPostObject(node, source, id)
        if (node.postString("display_type") != "SelfThread") continue
        val tweet = node.postObject("tweet_results")?.postObject("result") ?: continue
        val tweetId = tweet.postString("rest_id") ?: continue
        thread[tweetId] = tweet
    }
    val main = root ?: return null
    val authorId = thread.remove(id)?.xUser()?.postString("rest_id") ?: return main
    val byParent = thread.entries.filter { (_, tweet) -> tweet.xUser()?.postString("rest_id") == authorId }
        .groupBy { (_, tweet) -> tweet.postObject("reply_to_results")?.postString("rest_id") }
    val replies = buildList {
        var parentId = id
        while (true) {
            val (replyId, tweet) = byParent[parentId]?.singleOrNull() ?: break
            val reply = parseXPostObject(tweet, "https://x.com/i/status/$replyId", replyId, asContinuation = true) ?: break
            if (!reply.complete) break
            add(reply.root)
            parentId = replyId
        }
    }
    return main.copy(replies = replies)
}

private fun JsonObject.xUser(): JsonObject? = postObject("core")?.postObject("user_results")?.postObject("result")

internal fun parseXPostObject(
    tweet: JsonObject,
    source: String,
    id: String,
    asContinuation: Boolean = false,
): ParsedXPost? {
    val actualId = tweet.postString("rest_id") ?: tweet.postString("id_str")
    if (actualId != id) return null
    val details = tweet.postObject("details") ?: tweet.postObject("legacy") ?: tweet
    val note = tweet.postObject("note_tweet")?.let { node ->
        (node.postObject("result") ?: node).postObject("note_tweet_results")?.postObject("result")
    }
    val article = if (asContinuation) null else xArticleResult(tweet)
    val noteBody = note?.postString("text")
    val shortText = details.postString("full_text") ?: details.postString("text")
    val visibleText = shortText?.let { xVisibleText(it, details) }
    val body = noteBody ?: visibleText.orEmpty()
    val entities = when {
        noteBody != null -> note?.postObject("entity_set")?.postArray("urls").orEmpty()
        else -> details.postObject("entities")?.postArray("urls").orEmpty() + details.postArray("url_entities") +
            tweet.postArray("url_entities") + tweet.postObject("legacy")?.postObject("entities")?.postArray("urls").orEmpty()
    }
    val linkedArticle = if (asContinuation) null else entities.filterIsInstance<JsonObject>().firstNotNullOfOrNull { entity ->
        entity.postString("expanded_url")?.takeIf { xStandaloneArticleId(it) != null || xArticlePostId(it) != null }
    }
    val articleLink = article?.postString("rest_id")?.takeIf(xId::matches)
        ?.let { "https://x.com/i/article/$it" } ?: linkedArticle?.let { "https://x.com${requireNotNull(xPageUri(it)).path}" }
    val text = entities.fold(body) { current, entry ->
        val entity = entry as? JsonObject ?: return@fold current
        val short = entity.postString("url")?.takeIf(String::isNotEmpty)
        val expanded = entity.postString("expanded_url")
        when {
            short == null -> current
            expanded != null && expanded == linkedArticle -> current.replace(short, "")
            expanded?.startsWith("http") == true -> current.replace(short, expanded)
            else -> current
        }
    }
    val cardLink = article?.let { xRelayId(tweet.postObject("card")?.postString("id"), "Card") }
        ?.takeIf { postHttpsUri(it)?.host.equals("t.co", ignoreCase = true) }
    val postText = when {
        cardLink != null -> text.replace(cardLink, "").trim()
        article != null || articleLink != null -> text.trim()
        else -> text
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
    val attachments = media.distinctBy(PostMedia::url)
    val author = tweet.xUser()
    val user = author?.postObject("core") ?: author?.postObject("legacy") ?: tweet.postObject("user")
    val mediaCount = if (native.isNotEmpty()) native.size else
        tweet.postArray("photos").size + if (tweet.postObject("video") != null) 1 else 0
    if (postText.isBlank() && attachments.isEmpty() && mediaCount == 0 && article == null && articleLink == null) return null
    return ParsedXPost(
        root = SocialPost(
            sourceUrl = source,
            text = unescapePostHtml(postText),
            author = postAuthor(user?.postString("name"), user?.postString("screen_name")),
            media = attachments,
        ),
        expectedMedia = mediaCount,
        textTruncated = noteBody == null &&
            (note?.postString("is_expandable") == "true" || details.postString("truncated") == "true"),
        handle = user?.postString("screen_name"),
        nativeArticle = article != null,
        articleLink = articleLink,
        article = article?.let { parseXArticle(it, articleLink ?: source) },
    )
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

internal fun xPhoto(url: String?): PostMedia? {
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

internal fun xVideo(node: JsonObject): PostMedia? {
    val variants = node.postArray("variants").filterIsInstance<JsonObject>().mapNotNull { variant ->
        val url = variant.postString("url") ?: variant.postString("src") ?: return@mapNotNull null
        val uri = postHttpsUri(url)?.takeIf { it.host.equals("video.twimg.com", true) } ?: return@mapNotNull null
        val bitrate = (variant.postString("bitrate") ?: variant.postString("bit_rate"))?.toLongOrNull() ?: 0L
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
