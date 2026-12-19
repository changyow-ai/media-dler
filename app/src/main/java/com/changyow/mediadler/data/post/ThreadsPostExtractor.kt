package com.changyow.mediadler.data.post

import com.changyow.mediadler.core.extract.ThreadsEmbedParser
import com.changyow.mediadler.core.extract.ThreadsUrl
import com.changyow.mediadler.core.model.DownloadTarget
import com.changyow.mediadler.data.threads.THREADS_BROWSER_AGENT
import com.changyow.mediadler.data.threads.THREADS_HTML_ACCEPT
import com.changyow.mediadler.data.threads.ThreadsExtractor
import com.changyow.mediadler.data.threads.threadsNavigationHeaders
import com.changyow.mediadler.data.web.SitePageClient
import java.net.URI
import java.net.URLDecoder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull

class ThreadsPostExtractor(
    private val pages: SitePageClient = SitePageClient(maxChars = 8 * 1024 * 1024),
    private val threads: ThreadsExtractor = ThreadsExtractor(),
) : PostExtractor {
    override suspend fun extract(url: String): SocialPost {
        require(ThreadsUrl.isSupported(url)) { "不是 Threads 貼文網址" }
        val resolved = runInterruptible(Dispatchers.IO) { threads.resolvePostUrl(url) }
        val code = checkNotNull(ThreadsUrl.postCode(resolved)) { "Threads 分享網址未導向貼文" }
        val permalink = "https://www.threads.com/@${ThreadsUrl.handle(resolved)}/post/$code"
        val page = read(permalink) { ThreadsUrl.postCode(it) == code }
        val main = page?.let { parseThreadsPost(it, permalink) }
        if (main != null && main.post.media.size >= main.expectedMedia) return main.post

        val embedUrl = checkNotNull(ThreadsUrl.embedUrlOrNull(permalink))
        val embed = read(embedUrl) { candidate ->
            val unwrapped = candidate.substringBefore('?').removeSuffix("/").removeSuffix("/embed")
            candidate.substringBefore('?').removeSuffix("/").endsWith("/embed") &&
                ThreadsUrl.postCode(unwrapped) == code
        }
        val embedded = embed?.let { parseThreadsPost(it, permalink) ?: parseThreadsEmbed(it, permalink) }
        val post = main?.post?.let { content ->
            content.copy(
                text = content.text.ifBlank { embedded?.post?.text.orEmpty() },
                media = embedded?.post?.media?.takeIf { it.size > content.media.size } ?: content.media,
            )
        } ?: embedded?.post
        checkNotNull(post) { "無法取得 Threads 貼文正文或附件，請確認貼文可公開瀏覽" }
        val expected = maxOf(main?.expectedMedia ?: 0, embedded?.expectedMedia ?: 0)
        check(post.media.size >= expected) { "Threads 僅取得 ${post.media.size} / $expected 個附件" }
        return post
    }

    private suspend fun read(url: String, allowed: (String) -> Boolean): String? = try {
        pages.read(url, "Threads", THREADS_BROWSER_AGENT, allowed,
            accept = THREADS_HTML_ACCEPT, headers = threadsNavigationHeaders).html
    } catch (error: CancellationException) {
        throw error
    } catch (_: java.io.IOException) {
        null
    } catch (_: IllegalStateException) {
        null
    }
}

internal data class ParsedThreadsPost(val post: SocialPost, val expectedMedia: Int)

internal fun parseThreadsPost(html: String, permalink: String): ParsedThreadsPost? {
    val code = ThreadsUrl.postCode(permalink) ?: return null
    val nodes = postJsonScripts(html).flatMap(::threadsObjects).filter { node ->
        node.obj("data")?.obj("media") != null || node.text("code") == code ||
            (node.obj("user") != null && node.postId() != null)
    }.toList()
    val canonical = nodes.mapNotNull { it.obj("data")?.obj("media") }
    val root = canonical.firstOrNull { it.text("code") == code }
        ?: nodes.filter { it.text("code") == code && it.obj("user") != null }.maxByOrNull { it.completeness() }
        ?: return null
    if (root.info()?.flag("is_post_unavailable") == true) return null
    val user = root.obj("user")
    val author = postAuthor(user?.text("full_name"), user?.text("username") ?: ThreadsUrl.handle(permalink))
    val posts = authorPosts(root, canonical, nodes)
    val headers = mediaHeaders(permalink)
    val media = mutableListOf<PostMedia>()
    var expected = 0
    val texts = posts.mapNotNull { post ->
        val carousel = post.array("carousel_media")
        if (carousel != null) {
            expected += maxOf(carousel.size, post.number("carousel_media_count") ?: 0)
            media += carousel.mapNotNull { (it as? JsonObject)?.media(headers) }
        } else {
            val item = post.media(headers)
            if (item != null || post.number("media_type") in setOf(1, 2, 8)) expected++
            item?.let(media::add)
        }
        val caption = post.obj("caption")?.text("text")?.trim().orEmpty()
        val info = post.info()
        val snippet = info?.obj("snippet_attachment_info")
        val snippetText = snippet?.obj("text_fragments")?.array("fragments")
            ?.mapNotNull { (it as? JsonObject)?.text("plaintext") }?.joinToString("").orEmpty()
        val link = info?.obj("link_preview_attachment")?.text("url")?.let(::threadsOutboundLink)
        if (link != null && threadsInstagramReel.matches(link)) {
            expected++
            media += PostMedia(link, PostMediaKind.VIDEO, downloadWithYtDlp = true)
        }
        listOfNotNull(
            caption, snippet?.text("title")?.trim(), snippetText,
            link?.takeUnless { it in caption || it in snippetText },
        ).filter(String::isNotBlank).joinToString("\n\n").takeIf(String::isNotBlank)
    }
    val text = texts.joinToString("\n\n")
    val unique = media.distinctBy { it.url.substringBefore('?') }
    if (text.isBlank() && unique.isEmpty()) return null
    return ParsedThreadsPost(SocialPost(permalink, text, author, unique), expected - (media.size - unique.size))
}

private fun authorPosts(root: JsonObject, canonical: List<JsonObject>, fallback: List<JsonObject>): List<JsonObject> {
    val rootId = root.postId() ?: return listOf(root)
    val rootUser = root.obj("user") ?: return listOf(root)
    val authorId = rootUser.text("id") ?: rootUser.text("pk")
    val authorHandle = rootUser.text("username")
    val records = listOf(root) + canonical.filter { it !== root && it.postId() == rootId }
    val infoRecords = records.mapNotNull(JsonObject::info)
    val hasReplyConnections = infoRecords.any { it.obj("self_thread")?.obj("posts") != null || it.obj("direct_replies") != null }
    val scoped = infoRecords.flatMap { info ->
        val selfThread = info.obj("self_thread")?.obj("posts").edgeNodes()
        val directReplies = info.obj("direct_replies").edgeNodes().flatMap { node ->
            node.obj("posts")?.edgeNodes() ?: listOf(node.obj("post") ?: node)
        }
        selfThread + directReplies
    }
    val candidates = if (hasReplyConnections) scoped else fallback
    val replies = candidates.filter { record ->
        val user = record.obj("user") ?: return@filter false
        val sameAuthor = if (authorId != null) authorId == (user.text("id") ?: user.text("pk"))
        else authorHandle?.equals(user.text("username"), ignoreCase = true) == true
        sameAuthor && record.info()?.flag("is_post_unavailable") != true && record.postId() != null
    }.groupBy { it.postId() }.values.mapNotNull { candidates ->
        candidates.maxByOrNull { it.completeness() }
    }.groupBy { it.info()?.text("reply_to_post_id")?.substringBefore('_') }
    return buildList {
        add(root)
        val seen = mutableSetOf(rootId)
        var index = 0
        while (index < size) {
            for (reply in replies[get(index++).postId()].orEmpty()) {
                val id = reply.postId() ?: continue
                if (seen.add(id)) add(reply)
            }
        }
    }
}

private fun JsonObject?.edgeNodes(): List<JsonObject> = this?.array("edges")?.mapNotNull { edge ->
    (edge as? JsonObject)?.obj("node")
}.orEmpty()

private fun parseThreadsEmbed(embed: String, permalink: String): ParsedThreadsPost? {
    val scope = ThreadsEmbedParser.sharedPostHtml(embed, permalink)
    if (scope.isBlank()) return null
    val opening = postHtmlElements(scope, "div").firstOrNull { tag ->
        postHtmlAttributes(tag.value)["class"].orEmpty().split(' ').any { it.startsWith("OuterContainer") }
    }
    val metadata = postHtmlMetadata(embed)
    val metaTarget = metadata["og:url"].orEmpty().substringBefore('?').removeSuffix("/").removeSuffix("/embed")
    val matchesTarget = ThreadsUrl.postCode(metaTarget) == ThreadsUrl.postCode(permalink)
    if (opening == null && !matchesTarget) return null
    val block = opening?.let { postHtmlElementBody(scope, it) } ?: scope
    val body = sequenceOf("div", "span", "p")
        .flatMap { postHtmlElements(block, it) }
        .firstOrNull { element ->
            postHtmlAttributes(element.value)["class"].orEmpty().split(' ').any(threadsTextClass::matches)
        }?.let { postHtmlElementBody(block, it) }?.let(::postHtmlText).orEmpty()
    val metadataText = metadata["og:description"]?.takeIf { matchesTarget }
    val text = body.ifBlank { metadataText.orEmpty() }
    val headers = mediaHeaders(permalink)
    val media = ThreadsEmbedParser.parse(block, permalink)
        .sortedBy { item -> block.indexOf(item.thumbnailUrl ?: item.sourceUrl).let { if (it < 0) Int.MAX_VALUE else it } }
        .map { item ->
            PostMedia(
                url = item.sourceUrl,
                kind = if (item.isImage) PostMediaKind.IMAGE else PostMediaKind.VIDEO,
                headers = if (item.downloadTarget == DownloadTarget.DIRECT) headers else emptyMap(),
                downloadWithYtDlp = item.downloadTarget == DownloadTarget.PAGE,
                thumbnailUrl = item.thumbnailUrl,
            )
        }
    if (text.isBlank() && media.isEmpty()) return null
    return ParsedThreadsPost(SocialPost(permalink, text, ThreadsUrl.handle(permalink), media), media.size)
}

private fun threadsObjects(root: JsonObject): Sequence<JsonObject> = sequence {
    val queue = ArrayDeque<JsonElement>()
    queue.add(root)
    while (queue.isNotEmpty()) {
        when (val node = queue.removeLast()) {
            is JsonObject -> {
                yield(node)
                for (child in node.values.reversed()) if (child is JsonObject || child is JsonArray) queue.add(child)
            }
            is JsonArray -> for (child in node.asReversed()) if (child is JsonObject || child is JsonArray) queue.add(child)
            else -> Unit
        }
    }
}

private fun JsonObject.media(headers: Map<String, String>): PostMedia? {
    val video = array("video_versions")?.bestVariant(setOf("mp4"))
    val image = obj("image_versions2")?.array("candidates")?.bestVariant(threadsImageExtensions)
    if (video != null) return PostMedia(video, PostMediaKind.VIDEO, headers, "video/mp4", thumbnailUrl = image)
    if (number("media_type") == 2) return null
    return image?.let { PostMedia(it, PostMediaKind.IMAGE, headers) }
}

private fun JsonArray.bestVariant(extensions: Set<String>): String? = mapNotNull { it as? JsonObject }
    .mapNotNull { variant ->
        val url = variant.text("url") ?: return@mapNotNull null
        val uri = threadsWebUri(url) ?: return@mapNotNull null
        val host = uri.host.lowercase()
        val ext = uri.path.substringAfterLast('.', "").lowercase()
        if (uri.scheme != "https" || !host.endsWith(".cdninstagram.com") && !host.endsWith(".fbcdn.net") ||
            ext !in extensions
        ) return@mapNotNull null
        val resolution = (variant.number("width") ?: 0).toLong() * (variant.number("height") ?: 0)
        url to resolution
    }.maxByOrNull { it.second }?.first

private fun mediaHeaders(permalink: String) = mapOf("Referer" to permalink, "User-Agent" to THREADS_BROWSER_AGENT)

private fun threadsOutboundLink(url: String): String? {
    val uri = threadsWebUri(url) ?: return null
    if (!uri.host.equals("l.threads.com", ignoreCase = true)) return url
    val target = uri.rawQuery?.split('&')?.firstOrNull { it.startsWith("u=") }?.substring(2) ?: return null
    return runCatching { URLDecoder.decode(target, Charsets.UTF_8.name()) }.getOrNull()
        ?.takeIf { threadsWebUri(it) != null }
}

private fun threadsWebUri(url: String): URI? = runCatching { URI(url) }.getOrNull()?.takeIf {
    it.scheme in setOf("https", "http") && it.host != null && it.userInfo == null
}

private fun JsonObject.postId() = (text("pk") ?: text("id"))?.substringBefore('_')
private fun JsonObject.completeness() = threadsContentFields.count { field -> this[field]?.let { it != JsonNull } == true }
private fun JsonObject.info() = obj("text_post_app_info")
private fun JsonObject.obj(key: String) = get(key) as? JsonObject
private fun JsonObject.array(key: String) = get(key) as? JsonArray
private fun JsonObject.text(key: String) = (get(key) as? JsonPrimitive)?.contentOrNull
private fun JsonObject.number(key: String) = (get(key) as? JsonPrimitive)?.intOrNull
private fun JsonObject.flag(key: String) = (get(key) as? JsonPrimitive)?.booleanOrNull

private val threadsContentFields = setOf("caption", "carousel_media", "image_versions2", "video_versions", "text_post_app_info")
private val threadsImageExtensions = setOf("jpg", "jpeg", "png", "webp", "gif", "heic", "heif", "bmp")
private val threadsTextClass = Regex("""(?:Text|Caption|PostText)(?:Container|Body|Content)""", RegexOption.IGNORE_CASE)
private val threadsInstagramReel = Regex("""^https://(?:www\.)?instagram\.com/reels?/[^/?#]+/?(?:[?#].*)?$""", RegexOption.IGNORE_CASE)
