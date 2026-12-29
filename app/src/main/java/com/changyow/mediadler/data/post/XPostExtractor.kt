package com.changyow.mediadler.data.post

import com.changyow.mediadler.data.web.SitePageClient
import java.net.URI
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal class XPostExtractor(
    private val recoverPhotos: suspend (id: String, media: List<PostMedia>, expected: Int) -> List<PostMedia>?,
    private val pages: SitePageClient = SitePageClient(maxChars = 4 * 1024 * 1024),
    private val fetchInfo: PostInfoReader? = null,
) : PostExtractor {
    override suspend fun extract(url: String): SocialPost {
        xStandaloneArticleId(url)?.let { id ->
            val source = "https://x.com/i/article/$id"
            val article = readArticle(source, id)
                ?: error("無法取得 X 文章全文。請改從發佈這篇文章的公開貼文分享連結。")
            return threadPost(listOf(PostEntry(id, source, "", article = article.document, articleMedia = article.media)))
        }
        val status = xStatusMatch(url)
        val id = xArticlePostId(url) ?: requireNotNull(status?.groupValues?.get(1)) { "無法辨識 X 貼文連結" }
        val requestedPhoto = status?.groups?.get(2)?.value?.toIntOrNull() ?: 0
        val source = xStatusUrl(id)
        val webpage = recoverPostExtraction {
            suspend fun readStatus(target: String) =
                pages.read(target, "X", X_PAGE_AGENT, allowed = { xPostId(it) == id })

            val page = readStatus(source)
            val parsed = parseXPost(page.html, source, id) ?: run {
                if (page.url == source || "JavaScript is not available." !in page.html) return@recoverPostExtraction null
                parseXPost(readStatus(page.url).html, source, id) ?: return@recoverPostExtraction null
            }
            parsed.copy(handle = xPageUri(page.url)?.path?.split('/')?.getOrNull(1)
                ?.takeUnless { it == "i" } ?: parsed.handle)
        }
        val fx = readFxTwitterPost(id, "thread")
        val thread = mergeXPosts(listOfNotNull(webpage, fx))
        val requestedArticle = xArticlePostId(url)?.let { "https://x.com${requireNotNull(xPageUri(url)).path}" }
        val main = resolvePost(id, thread, requestedArticle, fx == null, requestedPhoto)
        val fxReplies = fx?.candidates.orEmpty().mapTo(mutableSetOf(), ParsedXPost::id)
        return main.toSocialPost { reply ->
            recoverPostExtraction { resolvePost(reply.id, reply, null, reply.id !in fxReplies) }
        }
    }

    private suspend fun resolvePost(
        id: String,
        initial: ParsedXPost?,
        requestedArticle: String?,
        lookupStatus: Boolean,
        requestedPhoto: Int = 0,
    ): ParsedXPost {
        val source = xStatusUrl(id)
        if (initial?.complete == true && initial.root.media.size >= requestedPhoto &&
            (requestedArticle == null || initial.article != null) &&
            (!lookupStatus || initial.root.media.isNotEmpty() || initial.article != null)
        ) return initial
        val embed = recoverPostExtraction {
            val endpoint = "https://cdn.syndication.twimg.com/tweet-result?id=$id&lang=en&token=${xEmbedToken(id)}"
            val page = pages.read(
                endpoint, "X", POST_BROWSER_AGENT, allowed = { it == endpoint },
                referer = "https://platform.twitter.com/", accept = "application/json",
            )
            postJsonObject(page.html)?.let { parseXPostObject(it, source, id) }
        }
        val status = if (lookupStatus && (embed?.complete != true || embed.root.media.isEmpty())) {
            readFxTwitterPost(id, "status")
        } else null
        val post = mergeXPosts(listOfNotNull(initial, embed, status))
        val articleExpected = requestedArticle != null || post?.articleExpected == true
        val article = post?.article ?: if (articleExpected) {
            val handle = post?.handle?.takeIf(xHandle::matches)
            val nativeUrl = requestedArticle ?: handle?.let { "https://x.com/$it/article/$id" }
            val link = post?.articleLink
            val full = nativeUrl?.let { readArticle(it, link?.let(::xStandaloneArticleId)) }
                ?: link?.takeUnless { it == nativeUrl }?.let { readArticle(it, xStandaloneArticleId(it)) }
            checkNotNull(full) { "無法取得 X 文章全文。請確認文章可公開瀏覽後再試。" }
        } else null
        val current = post ?: ParsedXPost(id, SocialPost(source, ""))
        val missingMedia = current.root.media.size < current.expectedMedia
        val needsText = current.textTruncated ||
            current.root.text.isBlank() && current.root.media.isEmpty() && current.quote == null
        val fallback = if (missingMedia || needsText && !articleExpected) readYtDlpPost(fetchInfo, source) else null
        val root = current.root
        val media = if (missingMedia || post == null) mergeXMedia(root.media, fallback?.media.orEmpty()) else root.media
        val expected = maxOf(current.expectedMedia, requestedPhoto)
        val needsPhotos = requestedPhoto > media.size || post == null && media.isEmpty() ||
            media.count { it.kind == PostMediaKind.IMAGE } < current.expectedPhotos
        val restored = if (needsPhotos && !articleExpected) {
            recoverPostExtraction { recoverPhotos(id, media, expected) }
        } else null
        val text = fallback?.text?.takeIf { needsText && it.length > root.text.length } ?: root.text
        val resolved = current.copy(
            root = root.copy(text = text, author = root.author ?: fallback?.author, media = restored ?: media),
            expectedMedia = expected,
            article = article,
            textTruncated = current.textTruncated && text == root.text,
        )
        check(resolved.readable) {
            "無法取得 X 貼文的完整內容或附件。請確認貼文可公開瀏覽後再試。"
        }
        return resolved
    }

    private suspend fun readFxTwitterPost(id: String, endpointName: String): ParsedXPost? = recoverPostExtraction {
        val endpoint = "https://api.fxtwitter.com/2/$endpointName/$id"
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

        fun hasInvalidStatusId(url: String): Boolean {
            val page = url.toHttpUrlOrNull() ?: return false
            if (page.host !in xHosts) return false
            val path = page.pathSegments.joinToString("/", prefix = "/")
            val id = xStatusPath.find(path)?.groupValues?.get(1) ?: return false
            return !xId.matches(id)
        }
    }
}

private const val X_PAGE_AGENT = "media-dler Android"
private val xHandle = Regex("[a-zA-Z0-9_]{1,15}")
internal val xId = Regex("[0-9]{1,20}")
private const val X_STATUS_PREFIX = """^/(?:[a-z0-9_]+|i/web)/status"""
private val xStatusPath = Regex("""$X_STATUS_PREFIX(?:/([^/]*)|$)""", RegexOption.IGNORE_CASE)
private val xPostPath = Regex("""$X_STATUS_PREFIX/(${xId.pattern})(?:/(?:photo/([0-9]+)|video/[0-9]+))?/?$""", RegexOption.IGNORE_CASE)
private val xArticlePostPath = Regex("""^/(?!i/)[a-z0-9_]{1,15}/article/([0-9]{1,20})/?$""", RegexOption.IGNORE_CASE)
private val xStandaloneArticlePath = Regex("""^/i/article/([0-9]{1,20})/?$""", RegexOption.IGNORE_CASE)
private val xHosts = setOf("x.com", "www.x.com", "mobile.x.com", "twitter.com", "www.twitter.com", "mobile.twitter.com", "m.twitter.com")
private val xPayload = Regex("""(?:\bvalue|"value")\s*:\s*("(?:[^"\\]++|\\.)*+")""")
private val javascriptHex = Regex("""\\\\|\\x([0-9a-fA-F]{2})""")

private fun xPageUri(url: String): URI? {
    val secure = if (url.startsWith("http://", ignoreCase = true)) "https://${url.substring(7)}" else url
    return postHttpsUri(secure)?.takeIf { it.host.lowercase() in xHosts }
}

private fun xStatusMatch(url: String): MatchResult? = xPageUri(url)?.path?.let(xPostPath::matchEntire)

internal fun xPostId(url: String): String? = xStatusMatch(url)?.groupValues?.get(1)

internal fun xArticlePostId(url: String): String? = xPageUri(url)?.path?.let(xArticlePostPath::matchEntire)?.groupValues?.get(1)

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
    val roots = mutableListOf<ParsedXPost>()
    val replies = mutableListOf<ParsedXPost>()
    for (node in xPostPageObjects(html)) {
        parseXPostObject(node, source, id)?.let(roots::add)
        if (node.postString("display_type") != "SelfThread") continue
        val result = node.postObject("tweet_results")?.postObject("result") ?: continue
        val tweet = result.postObject("tweet") ?: result
        val replyId = tweet.postString("rest_id")?.takeIf(xId::matches) ?: continue
        if (replyId != id) parseXPostObject(tweet, xStatusUrl(replyId), replyId)?.let(replies::add)
    }
    val main = mergeXPosts(roots) ?: return null
    return main.copy(candidates = replies)
}

private fun JsonObject.xUser(): JsonObject? = postObject("core")?.postObject("user_results")?.postObject("result")

private fun JsonObject.xQuote(details: JsonObject): PostQuote? {
    val result = postObject("quoted_status_result")?.postObject("result") ?: postObject("quoted_tweet")
        ?: postObject("quoted_status")
    val tweet = result?.postObject("tweet") ?: result
    val id = (tweet?.postString("rest_id") ?: tweet?.postString("id_str")
        ?: details.postString("quoted_status_id_str"))?.takeIf(xId::matches) ?: return null
    val source = xStatusUrl(id)
    val quoted = tweet?.let { parseXPostObject(it, source, id, includeQuote = false) }
    return PostQuote(source, quoted?.root?.text.orEmpty(), quoted?.root?.author, quoted?.publishedAt)
}

private fun parseXPostObject(
    tweet: JsonObject,
    source: String,
    id: String,
    includeQuote: Boolean = true,
): ParsedXPost? {
    val actualId = tweet.postString("rest_id") ?: tweet.postString("id_str")
    if (actualId != id) return null
    val legacy = tweet.postObject("legacy")
    val details = tweet.postObject("details") ?: legacy ?: tweet
    val note = tweet.postObject("note_tweet")?.let { node ->
        (node.postObject("result") ?: node).postObject("note_tweet_results")?.postObject("result")
    }
    val quote = if (includeQuote) tweet.xQuote(details) else null
    val article = xArticleResult(tweet)
    val noteBody = note?.postString("text")
    val shortText = details.postString("full_text") ?: details.postString("text")
    val visibleText = shortText?.let { xVisibleText(it, details) }
    val body = noteBody ?: visibleText.orEmpty()
    val entities = when {
        noteBody != null -> note?.postObject("entity_set")?.postArray("urls").orEmpty()
        else -> details.postObject("entities")?.postArray("urls").orEmpty() + details.postArray("url_entities") +
            tweet.postArray("url_entities") + legacy?.postObject("entities")?.postArray("urls").orEmpty()
    }
    val articleId = article?.postString("rest_id")?.takeIf(xId::matches)
        ?: xRelayId(article?.postString("id"), "ArticleEntity")?.takeIf(xId::matches)
    val linkedArticle = if (article == null) null else entities.filterIsInstance<JsonObject>().firstNotNullOfOrNull { entity ->
        entity.postString("expanded_url")?.takeIf {
            xArticlePostId(it) == id || xStandaloneArticleId(it)?.let { target -> articleId == null || target == articleId } == true
        }
    }
    val articleLink = articleId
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
    val photos = tweet.postArray("photos")
    val media = native.mapNotNull(::xNativeMedia).ifEmpty {
        val images = photos.filterIsInstance<JsonObject>().mapNotNull { photo ->
            xPhoto(photo.postString("url"))
        }
        val video = tweet.postObject("video")?.let(::xVideo)
        images + listOfNotNull(video)
    }
    val author = tweet.xUser()
    val user = author?.postObject("core") ?: author?.postObject("legacy") ?: tweet.postObject("user")
    val mediaCount = if (native.isNotEmpty()) native.size else
        photos.size + if (tweet.postObject("video") != null) 1 else 0
    val authorId = (author?.postString("rest_id") ?: details.postString("user_id_str")
        ?: user?.postString("id_str"))?.takeIf(xId::matches)
    val replyTo = (tweet.postObject("reply_to_results")?.postString("rest_id")
        ?: details.postString("in_reply_to_status_id_str"))?.takeIf(xId::matches)
    if (postText.isBlank() && media.isEmpty() && mediaCount == 0 && article == null && quote == null && replyTo == null) return null
    return ParsedXPost(
        id = id,
        authorId = authorId,
        replyTo = replyTo,
        publishedAt = details.xPublishedAt() ?: legacy?.xPublishedAt() ?: tweet.xPublishedAt(),
        quote = quote,
        threadId = (details.postObject("self_thread")?.postString("id_str")
            ?: details.postString("conversation_id_str"))?.takeIf(xId::matches),
        root = SocialPost(
            sourceUrl = source,
            text = unescapePostHtml(postText).withoutQuoteLink(quote),
            author = postAuthor(user?.postString("name"), user?.postString("screen_name")),
            media = media,
        ),
        expectedMedia = mediaCount,
        expectedPhotos = if (native.isEmpty()) photos.size else native.count { it.postString("type") == "photo" },
        textTruncated = noteBody == null &&
            (note?.postString("is_expandable") == "true" || details.postString("truncated") == "true"),
        handle = user?.postString("screen_name"),
        articleExpected = article != null,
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

internal fun xNativeMedia(node: JsonObject): PostMedia? = when (node.postString("type")) {
    "photo" -> xPhoto(node.postString("media_url_https") ?: node.postString("url"))
    "video", "animated_gif", "gif" -> xVideo(node.postObject("video_info") ?: node)
        ?.copy(thumbnailUrl = node.postString("media_url_https") ?: node.postString("thumbnail_url"))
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

internal fun xVideoUri(url: String): URI? = postHttpsUri(url)?.takeIf { it.host.equals("video.twimg.com", true) }

internal fun xVideo(node: JsonObject): PostMedia? {
    val formats = node.postArray("variants") + node.postArray("formats") + node
    val variants = formats.filterIsInstance<JsonObject>().mapNotNull { variant ->
        val url = variant.postString("url") ?: variant.postString("src") ?: return@mapNotNull null
        val uri = xVideoUri(url) ?: return@mapNotNull null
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
