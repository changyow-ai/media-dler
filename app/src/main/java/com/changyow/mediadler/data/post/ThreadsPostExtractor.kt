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
import java.time.Instant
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
        if (main?.complete == true) return main.post

        val embedUrl = checkNotNull(ThreadsUrl.embedUrlOrNull(permalink))
        val embed = read(embedUrl) { candidate ->
            val unwrapped = candidate.substringBefore('?').removeSuffix("/").removeSuffix("/embed")
            candidate.substringBefore('?').removeSuffix("/").endsWith("/embed") &&
                ThreadsUrl.postCode(unwrapped) == code
        }
        val embedded = embed?.let { parseThreadsEmbed(it, permalink) }
        val result = checkNotNull(main?.withEmbed(embedded) ?: embedded) {
            "無法取得 Threads 貼文正文或附件，請確認貼文可公開瀏覽"
        }
        check(result.complete) {
            "Threads 僅取得 ${result.post.media.size} / ${result.expectedMedia} 個附件"
        }
        return result.post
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

internal data class ParsedThreadsEntry(val entry: PostEntry, val expectedMedia: Int) {
    val hasContent = entry.text.isNotBlank() || entry.quote != null || expectedMedia > 0
}

internal class ParsedThreadsPost(private val entries: List<ParsedThreadsEntry>, interrupted: Boolean = false) {
    val post = threadPost(entries.map { it.entry }, interrupted)
    val expectedMedia = entries.sumOf { it.expectedMedia }
    val complete = post.media.size >= expectedMedia

    fun withEmbed(embed: ParsedThreadsPost?): ParsedThreadsPost {
        if (embed == null || embed.post.sourceUrl != post.sourceUrl) return this
        val code = ThreadsUrl.postCode(post.sourceUrl)
        val rootId = entries.first().entry.id
        val otherId = embed.entries.first().entry.id
        if (rootId != otherId && rootId != code && otherId != code) return this
        val replies = embed.entries.drop(1).associateByTo(linkedMapOf()) { it.entry.id }
        val completed = entries.mapIndexed { index, main ->
            val other = if (index == 0) embed.entries.first() else replies.remove(main.entry.id) ?: return@mapIndexed main
            val entry = main.entry.copy(
                id = if (index == 0 && rootId == code) otherId else main.entry.id,
                sourceUrl = main.entry.sourceUrl ?: other.entry.sourceUrl,
                text = main.entry.text.ifBlank { other.entry.text },
                author = main.entry.author?.takeUnless { it.startsWith("@") }
                    ?: other.entry.author?.takeUnless { it.startsWith("@") } ?: main.entry.author,
                publishedAt = main.entry.publishedAt ?: other.entry.publishedAt,
                replyTo = main.entry.replyTo ?: other.entry.replyTo,
                quote = main.entry.quote ?: other.entry.quote,
                media = other.entry.media.takeIf { it.size > main.entry.media.size } ?: main.entry.media,
            )
            ParsedThreadsEntry(entry, maxOf(main.expectedMedia, other.expectedMedia))
        }
        return ParsedThreadsPost(completed + replies.values, post.threadInterrupted || embed.post.threadInterrupted)
    }
}

internal fun parseThreadsPost(html: String, permalink: String): ParsedThreadsPost? {
    val code = ThreadsUrl.postCode(permalink)?.takeIf(threadsCode::matches) ?: return null
    val nodes = postJsonScripts(html).flatMap(::threadsObjects).filter { node ->
        node.obj("data")?.obj("media") != null || node.text("code") == code ||
            (node.obj("user") != null && node.postId() != null)
    }.toList()
    val canonical = nodes.mapNotNull { it.obj("data")?.obj("media") }
    val root = canonical.firstOrNull { it.text("code") == code }
        ?: nodes.filter { it.text("code") == code && it.obj("user") != null }.maxByOrNull { it.completeness() }
        ?: return null
    if (root.unavailable()) return null
    val handle = root.obj("user")?.text("username") ?: ThreadsUrl.handle(permalink)
    fun parseEntry(post: JsonObject): ParsedThreadsEntry {
        val user = post.obj("user")
        val username = user?.text("username") ?: handle
        val source = if (post === root) permalink else post.permalink(username)
        val headers = mediaHeaders(source ?: permalink)
        val media = mutableListOf<PostMedia>()
        val carousel = post.array("carousel_media")
        var expected = if (carousel != null) {
            media += carousel.mapNotNull { (it as? JsonObject)?.media(headers) }
            maxOf(carousel.size, post.number("carousel_media_count") ?: 0)
        } else {
            post.media(headers)?.let(media::add)
            if (media.isNotEmpty() || post.number("media_type") in setOf(1, 2, 8)) 1 else 0
        }
        val link = post.link()
        if (link != null && threadsInstagramReel.matches(link)) {
            expected++
            media += PostMedia(link, PostMediaKind.VIDEO, downloadWithYtDlp = true)
        }
        val quote = post.info()?.obj("share_info")?.obj("quoted_post")?.let { quoted ->
            val account = quoted.obj("user")
            PostQuote(
                sourceUrl = quoted.permalink(account?.text("username")),
                text = quoted.body(quoted.link()),
                author = postAuthor(account?.text("full_name"), account?.text("username")),
                publishedAt = quoted.publishedAt(),
            )
        }
        val entry = PostEntry(
            id = post.postId() ?: code,
            sourceUrl = source,
            text = post.body(link),
            author = postAuthor(user?.text("full_name"), username),
            publishedAt = post.publishedAt(),
            replyTo = post.parentId(),
            quote = quote,
            media = media,
        )
        return ParsedThreadsEntry(entry, expected)
    }

    val first = parseEntry(root)
    if (!first.hasContent) return null
    val (replies, cut) = authorReplies(root, canonical, nodes)
    var interrupted = cut
    val entries = mutableListOf(first)
    val seen = mutableSetOf(first.entry.id)
    var index = 0
    while (index < entries.size) {
        for (reply in replies[entries[index++].entry.id].orEmpty()) {
            if (!seen.add(checkNotNull(reply.postId()))) continue
            val next = if (reply.unavailable()) null else parseEntry(reply)
            if (next == null || !next.hasContent) interrupted = true else entries.add(next)
        }
    }
    return ParsedThreadsPost(entries, interrupted)
}

private fun JsonObject.permalink(username: String?): String? {
    val code = text("code")?.takeIf(threadsCode::matches) ?: return null
    return username?.let { "https://www.threads.com/@$it/post/$code" }?.takeIf(ThreadsUrl::isSupported)
}

private fun JsonObject.publishedAt(): String? = text("taken_at")?.toLongOrNull()
    ?.takeIf { it in 1..Instant.MAX.epochSecond }?.let { Instant.ofEpochSecond(it).toString() }

private fun JsonObject.link() = info()?.obj("link_preview_attachment")?.text("url")?.let(::threadsOutboundLink)

private fun JsonObject.body(link: String?): String {
    val caption = obj("caption")?.text("text")?.trim().orEmpty()
    val snippet = info()?.obj("snippet_attachment_info")
    val snippetText = snippet?.obj("text_fragments")?.array("fragments")
        ?.mapNotNull { (it as? JsonObject)?.text("plaintext") }?.joinToString("").orEmpty()
    return listOfNotNull(
        caption, snippet?.text("title")?.trim(), snippetText,
        link?.takeUnless { it in caption || it in snippetText },
    ).filter(String::isNotBlank).joinToString("\n\n")
}

private data class AuthorReplies(
    val byParent: Map<String?, List<JsonObject>> = emptyMap(),
    val interrupted: Boolean = false,
)

private fun authorReplies(root: JsonObject, canonical: List<JsonObject>, fallback: List<JsonObject>): AuthorReplies {
    val rootId = root.postId() ?: return AuthorReplies()
    val rootUser = root.obj("user") ?: return AuthorReplies()
    val authorId = rootUser.text("id") ?: rootUser.text("pk")
    val authorHandle = rootUser.text("username")
    val records = listOf(root) + canonical.filter { it !== root && it.postId() == rootId }
    val infoRecords = records.mapNotNull(JsonObject::info)
    val selfThreads = infoRecords.mapNotNull { it.obj("self_thread")?.obj("posts") }
    val directReplies = infoRecords.mapNotNull { it.obj("direct_replies") }
    val continuations = selfThreads.flatMap { it.edgeNodes() }
    val candidates = if (selfThreads.isEmpty() && directReplies.isEmpty()) fallback else {
        continuations + directReplies.flatMap { it.edgeNodes() }.flatMap { node ->
            node.obj("posts")?.edgeNodes() ?: listOf(node.obj("post") ?: node)
        }
    }
    val byId = candidates.filter { record ->
        val user = record.obj("user") ?: return@filter false
        val sameAuthor = if (authorId != null) authorId == (user.text("id") ?: user.text("pk"))
        else authorHandle?.equals(user.text("username"), ignoreCase = true) == true
        sameAuthor && record.postId() != null
    }.groupBy { it.postId() }.mapValues { (_, versions) ->
        versions.maxBy { if (it.unavailable()) -1 else it.completeness() }
    }
    val ancestors = mutableSetOf(rootId)
    var parent = root.parentId()
    while (parent != null && ancestors.add(parent)) parent = byId[parent]?.parentId()
    val known = fallback.mapNotNullTo(ancestors.toMutableSet()) { it.postId() }
    val interrupted = selfThreads.any { it.obj("page_info")?.flag("has_next_page") == true } ||
        continuations.any { record ->
            val id = record.postId()
            if (id in ancestors) return@any false
            val replyTo = record.parentId()
            (record.unavailable() && record.obj("user") == null) ||
                (id in byId && replyTo != null && replyTo !in known)
        }
    return AuthorReplies(byId.values.groupBy { it.parentId() }, interrupted)
}

private fun JsonObject?.edgeNodes(): List<JsonObject> = this?.array("edges")?.mapNotNull { edge ->
    (edge as? JsonObject)?.obj("node")
}.orEmpty()

internal fun parseThreadsEmbed(embed: String, permalink: String): ParsedThreadsPost? {
    val data = parseThreadsPost(embed, permalink)
    if (data?.complete == true) return data
    val rendered = parseRenderedThreadsPost(embed, permalink)
    return data?.withEmbed(rendered) ?: rendered
}

private fun parseRenderedThreadsPost(embed: String, permalink: String): ParsedThreadsPost? {
    val code = ThreadsUrl.postCode(permalink)?.takeIf(threadsCode::matches) ?: return null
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
    val entry = PostEntry(
        id = code,
        sourceUrl = permalink,
        text = text,
        author = postAuthor(null, ThreadsUrl.handle(permalink)),
        media = media,
    )
    return ParsedThreadsPost(listOf(ParsedThreadsEntry(entry, media.size)))
}

private fun threadsObjects(root: JsonObject): Sequence<JsonObject> = sequence {
    val queue = ArrayDeque<JsonElement>()
    queue.add(root)
    while (queue.isNotEmpty()) {
        when (val node = queue.removeLast()) {
            is JsonObject -> {
                yield(node)
                for ((field, child) in node.entries.reversed()) {
                    if (field != "quoted_post" && (child is JsonObject || child is JsonArray)) queue.add(child)
                }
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

private val threadsCode = Regex("[A-Za-z0-9_-]+")
private val threadsNativeId = Regex("[0-9]+(?:_[0-9]+)?")
private fun String.nativeId() = takeIf(threadsNativeId::matches)?.substringBefore('_')
private fun JsonObject.postId() = text("pk")?.nativeId() ?: text("id")?.nativeId()
private fun JsonObject.parentId() = info()?.text("reply_to_post_id")?.nativeId()
private fun JsonObject.unavailable() = info()?.flag("is_post_unavailable") == true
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
