package com.changyow.mediadler.data.post

import com.changyow.mediadler.data.web.SitePageClient
import java.io.IOException
import java.net.URI
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

class RedditPostExtractor(
    private val pages: SitePageClient = SitePageClient(maxChars = 8 * 1024 * 1024),
) : PostExtractor {
    override suspend fun extract(url: String): SocialPost {
        require(redditPostId(url) != null || redditShareUrl(url)) { "不是 Reddit 貼文網址" }
        val directId = redditPostId(url)
        val shared = if (directId == null) {
            val secureUrl = url.replaceFirst(Regex("^http:", RegexOption.IGNORE_CASE), "https:")
            pages.read(secureUrl, "Reddit", redditUserAgent, allowed = { redditPostId(it) != null || redditShareUrl(it) })
        } else null
        val resolved = shared?.url ?: url
        val id = checkNotNull(redditPostId(resolved)) { "Reddit 分享網址未導向貼文" }
        val permalink = canonicalRedditUrl(resolved, id)
        val json = read(
            url = "${permalink.trimEnd('/')}/.json?raw_json=1&limit=1",
            allowed = { candidate -> redditPostId(candidate) == id && redditUri(candidate)?.path?.endsWith(".json") == true },
            accept = "application/json",
        )
        val post = json?.let { parseRedditJson(it.html, permalink, id) }
        if (post != null) return post
        val page = shared ?: read(permalink, allowed = { redditPostId(it) == id })
        val main = page?.let { parseRedditHtml(it.html, canonicalRedditUrl(it.url, id), id) }
        if (main != null) return main
        val embedUrl = "https://$redditEmbedHost${URI(permalink).rawPath}"
        val embed = read(embedUrl, allowed = { candidate ->
            webUri(candidate)?.let { uri ->
                uri.host.equals(redditEmbedHost, ignoreCase = true) &&
                    redditPostPath.matchEntire(uri.path)?.groupValues?.get(1) == id
            } == true
        })
        return checkNotNull(embed?.let { parseRedditEmbed(it.html, permalink, id) }) {
            "無法取得 Reddit 貼文正文或附件，請確認貼文可公開瀏覽"
        }
    }

    private suspend fun read(
        url: String,
        allowed: (String) -> Boolean,
        accept: String = "text/html,application/xhtml+xml",
    ): SitePageClient.Page<String>? = try {
        pages.read(url, "Reddit", redditUserAgent, allowed, accept = accept)
    } catch (error: CancellationException) {
        throw error
    } catch (_: IOException) {
        null
    } catch (_: IllegalStateException) {
        null
    }
}

internal fun parseRedditJson(json: String, permalink: String, id: String): SocialPost? {
    val response = runCatching { Json.parseToJsonElement(json) }.getOrNull()
    val listing = ((response as? JsonArray)?.firstOrNull() ?: response) as? JsonObject ?: return null
    val post = listing.obj("data")?.array("children").orEmpty().asSequence()
        .mapNotNull { (it as? JsonObject)?.obj("data") }
        .firstOrNull { it.text("id") == id } ?: return null
    val sourceUrl = redditPermalink(post.text("permalink"), permalink, id)
    val headers = redditMediaHeaders(sourceUrl)
    val parent = post.array("crosspost_parent_list")?.firstOrNull() as? JsonObject
    val media = post.media(headers).ifEmpty { parent?.media(headers).orEmpty() }
    val expectedGallery = post.obj("gallery_data")?.array("items")?.size ?: parent?.obj("gallery_data")?.array("items")?.size
    if (expectedGallery != null && media.size < expectedGallery) return null
    if (post.text("is_video") == "true" && media.none { it.kind == PostMediaKind.VIDEO }) return null
    val target = post.text("url_overridden_by_dest") ?: post.text("url")
    val link = target?.takeIf { media.isEmpty() && webUri(it) != null && redditPostId(it) != id }
    val body = post.text("selftext").orEmpty().ifBlank {
        parent?.text("selftext").orEmpty()
    }.takeUnless { it == "[removed]" || it == "[deleted]" }
    val text = redditText(post.text("title"), body, link)
    if (text.isBlank() && media.isEmpty()) return null
    if (post.text("author") == "[deleted]" && body.isNullOrBlank() && media.isEmpty() && link == null) return null
    return SocialPost(sourceUrl, text, post.text("author")?.takeUnless { it == "[deleted]" }, media)
}

internal fun parseRedditHtml(html: String, permalink: String, id: String): SocialPost? {
    val postTag = postHtmlElements(html, "shreddit-post").firstOrNull { tag ->
        val attributes = postHtmlAttributes(tag.value)
        (attributes["post-id"] ?: attributes["id"])?.removePrefix("t3_") == id
    }
    if (postTag == null) return redditStructuredPost(html, permalink, id)
    val attributes = postHtmlAttributes(postTag.value)
    val sourceUrl = redditPermalink(attributes["permalink"], permalink, id)
    val post = postHtmlElementBody(html, postTag) ?: return null
    val bodyHtml = postHtmlElements(post, "shreddit-post-text-body").firstOrNull()
        ?.let { postHtmlElementBody(post, it) } ?: redditSlot(post, "text-body").orEmpty()
    val mediaHtml = redditSlot(post, "post-media-container").orEmpty()
    val headers = redditMediaHeaders(sourceUrl)
    val videos = redditPlayers(mediaHtml, headers)
    val imageContainer = if (videos.isEmpty() || postHtmlElements(mediaHtml, "gallery-carousel").any()) mediaHtml else ""
    val images = redditImages(imageContainer, headers)
    val inlineMedia = (redditPlayers(bodyHtml, headers) + redditImages(bodyHtml, headers)).map { it.second }
    val media = ((videos + images).sortedBy { it.first }.map { it.second } + inlineMedia)
        .distinctBy { redditMediaIdentity(it.url) }
        .ifEmpty {
            val target = attributes["content-href"]
            listOfNotNull(target?.let { redditImage(it, headers) ?: redditVideo(it, headers) })
        }
    val contentLink = attributes["content-href"]?.takeIf { media.isEmpty() && webUri(it) != null && redditPostId(it) != id }
    val title = attributes["post-title"] ?: postHtmlElements(post, "h1").firstOrNull()
        ?.let { postHtmlElementBody(post, it) }?.let(::postHtmlText)
    val text = redditText(title, postHtmlText(bodyHtml), contentLink)
    if (text.isBlank() && media.isEmpty()) return redditStructuredPost(html, sourceUrl, id)
    return SocialPost(sourceUrl, text, attributes["author"]?.removePrefix("u/")?.takeUnless { it == "[deleted]" }, media)
}

/** Reddit's published embed includes the body and native player or gallery, scoped to one post. */
internal fun parseRedditEmbed(html: String, permalink: String, id: String): SocialPost? {
    val wrapper = postHtmlElements(html, "div").firstOrNull {
        postHtmlAttributes(it.value)["id"] == "t3_$id-embed-wrapper"
    } ?: return null
    val post = postHtmlElementBody(html, wrapper) ?: return null
    val links = postHtmlElements(post, "a").map { it to postHtmlAttributes(it.value) }.toList()
    val (titleTag, titleAttributes) = links.firstOrNull { (_, attributes) ->
        attributes["id"] == "embed-title" && redditPostId(attributes["href"].orEmpty()) == id
    } ?: return null
    val sourceUrl = redditPermalink(titleAttributes["href"], permalink, id)
    val title = postHtmlElementBody(post, titleTag)?.let(::postHtmlText) ?: return null
    val body = postHtmlElements(post, "div").firstOrNull {
        postHtmlAttributes(it.value)["id"] == "t3_$id-post-rtjson-content"
    }?.let { postHtmlElementBody(post, it) }?.let(::postHtmlText)
    val author = links.asSequence().mapNotNull { (_, attributes) ->
        redditUri(attributes["href"].orEmpty())?.path?.let { redditUserPath.matchEntire(it)?.groupValues?.get(1) }
    }.firstOrNull()
    val headers = redditMediaHeaders(sourceUrl)
    val gallery = postHtmlElements(post, "gallery-carousel").firstOrNull {
        postHtmlAttributes(it.value)["post-id"] == "t3_$id"
    }?.let { postHtmlElementBody(post, it) }
    val videos = redditPlayers(post, headers)
    val images = when {
        gallery != null -> redditImages(gallery, headers)
        videos.isNotEmpty() -> emptyList()
        else -> redditImages(post, headers)
    }
    val media = if (gallery == null) (videos + images).map { it.second } else {
        (redditPlayers(gallery, headers) + images).sortedBy { it.first }.map { it.second }
    }.distinctBy { redditMediaIdentity(it.url) }
    if (gallery != null) {
        val expected = postHtmlElements(gallery, "li").count { postHtmlAttributes(it.value)["slot"]?.startsWith("page-") == true }
        if (media.size < expected) return null
    }
    val text = redditText(title, body, null)
    if (text.isBlank() && media.isEmpty()) return null
    return SocialPost(sourceUrl, text, author, media)
}

private fun redditStructuredPost(html: String, permalink: String, id: String): SocialPost? {
    val schema = postJsonScripts(html).flatMap { root ->
        sequenceOf(root) + root.array("@graph").orEmpty().asSequence().mapNotNull { it as? JsonObject }
    }.firstOrNull {
        it.text("@type") == "DiscussionForumPosting" && redditPostId(it.text("url").orEmpty()) == id
    } ?: return null
    val text = redditText(schema.text("headline"), schema.text("articleBody") ?: schema.text("text"), null)
    if (text.isBlank()) return null
    return SocialPost(permalink, text, schema.obj("author")?.text("name"))
}

private fun JsonObject.media(headers: Map<String, String>): List<PostMedia> {
    val hostedVideo = obj("secure_media")?.obj("reddit_video") ?: obj("media")?.obj("reddit_video")
    val video = hostedVideo?.redditVideo(headers)
    if (video != null) return listOf(video)
    val metadata = obj("media_metadata")
    val orderedMedia = obj("gallery_data")?.array("items")?.mapNotNull { item ->
        (item as? JsonObject)?.text("media_id")?.let { metadata?.obj(it) }
    } ?: metadata?.values?.mapNotNull { it as? JsonObject }.orEmpty()
    val gallery = orderedMedia.mapNotNull { item ->
        val source = item.obj("s") ?: return@mapNotNull null
        source.redditVideo(headers) ?: sequenceOf("u", "gif")
            .mapNotNull { key -> source.text(key)?.let { redditImage(it, headers, item.text("m")) } }
            .firstOrNull()
    }
    if (gallery.isNotEmpty()) return gallery
    val direct = (text("url_overridden_by_dest") ?: text("url"))?.let { url ->
        redditImage(url, headers) ?: redditVideo(url, headers)
    }
    if (direct != null) return listOf(direct)
    val preview = obj("preview")
    if (text("post_hint") == "image") {
        return preview?.array("images").orEmpty().mapNotNull { item ->
            (item as? JsonObject)?.obj("source")?.text("url")?.let { redditImage(it, headers) }
        }
    }
    return listOfNotNull(preview?.obj("reddit_video_preview")?.redditVideo(headers))
}

private fun JsonObject.redditVideo(headers: Map<String, String>): PostMedia? =
    sequenceOf("dash_url", "hls_url", "fallback_url", "mp4").mapNotNull { key ->
        text(key)?.let { redditVideo(it, headers) }
    }.firstOrNull()

private fun redditSlot(html: String, slot: String): String? = sequenceOf("div", "section", "span")
    .flatMap { postHtmlElements(html, it) }
    .firstOrNull { postHtmlAttributes(it.value)["slot"] == slot }
    ?.let { postHtmlElementBody(html, it) }

private fun redditPlayers(html: String, headers: Map<String, String>): List<Pair<Int, PostMedia>> =
    sequenceOf("shreddit-player", "shreddit-player-2", "shreddit-player-static", "shreddit-player-static-hlsjs", "video")
        .flatMap { postHtmlElements(html, it) }.mapNotNull { player ->
            val attributes = postHtmlAttributes(player.value)
            val sources = postHtmlElementBody(html, player)?.let { body ->
                postHtmlElements(body, "source").mapNotNull { postHtmlAttributes(it.value)["src"] }.toList()
            }.orEmpty()
            val urls = listOfNotNull(attributes["src"], attributes["hls-url"], attributes["dash-url"]) + sources +
                listOfNotNull(attributes["preview"])
            val media = urls.mapNotNull { redditVideo(it, headers) }.maxByOrNull { it.downloadWithYtDlp }
            media?.let { player.range.first to it }
        }.toList()

private fun redditImages(html: String, headers: Map<String, String>): List<Pair<Int, PostMedia>> =
    postHtmlElements(html, "img").mapNotNull { image ->
        val attributes = postHtmlAttributes(image.value)
        val largest = attributes["srcset"]?.split(',')?.mapNotNull { candidate ->
            val parts = candidate.trim().split(Regex("\\s+"), limit = 2)
            val width = parts.getOrNull(1)?.trimEnd('w')?.toIntOrNull() ?: return@mapNotNull null
            parts[0] to width
        }?.maxByOrNull { it.second }?.first
        val url = largest ?: attributes["src"] ?: attributes["data-src"] ?: return@mapNotNull null
        redditImage(url, headers)?.let { image.range.first to it }
    }.toList()

private fun redditImage(rawUrl: String, headers: Map<String, String>, mimeType: String? = null): PostMedia? {
    val url = unescapePostHtml(rawUrl)
    val uri = webUri(url) ?: return null
    if (uri.host.lowercase() !in redditImageHosts || uri.path.substringAfterLast('.', "").lowercase() !in redditImageExtensions) {
        return null
    }
    return PostMedia(url, PostMediaKind.IMAGE, headers, mimeType?.takeIf { it.startsWith("image/") })
}

private fun redditVideo(rawUrl: String, headers: Map<String, String>): PostMedia? {
    val url = unescapePostHtml(rawUrl)
    val uri = webUri(url) ?: return null
    if (uri.host.lowercase() !in redditVideoHosts) return null
    return when (uri.path.substringAfterLast('.', "").lowercase()) {
        "mpd", "m3u8" -> PostMedia(url, PostMediaKind.VIDEO, headers, downloadWithYtDlp = true)
        "mp4" -> PostMedia(url, PostMediaKind.VIDEO, headers, "video/mp4")
        else -> url.takeIf { uri.host.equals("v.redd.it", ignoreCase = true) && redditShortPath.matches(uri.path) }
            ?.let {
                val manifest = URI(uri.scheme, uri.authority, "${uri.path.trimEnd('/')}/HLSPlaylist.m3u8", uri.query, null)
                PostMedia(manifest.toString(), PostMediaKind.VIDEO, headers, downloadWithYtDlp = true)
            }
    }
}

private fun redditMediaIdentity(url: String): String {
    val uri = webUri(url) ?: return url
    return if (uri.host.equals("v.redd.it", ignoreCase = true)) uri.path.trim('/').substringBefore('/')
    else uri.path.substringAfterLast('/')
}

private fun redditText(title: String?, body: String?, link: String?): String =
    listOfNotNull(title, body, link?.takeUnless { body.orEmpty().contains(it) })
        .map(String::trim).filter(String::isNotBlank).distinct().joinToString("\n\n")

private fun redditMediaHeaders(permalink: String) = mapOf("Referer" to permalink, "User-Agent" to redditUserAgent)

internal fun redditPostId(url: String): String? {
    val uri = redditUri(url) ?: return null
    val path = uri.path.removeSuffix("/.json").removeSuffix(".json")
    return if (uri.host.equals("redd.it", ignoreCase = true)) {
        redditShortPath.matchEntire(path)?.groupValues?.get(1)
    } else redditPostPath.matchEntire(path)?.groupValues?.get(1)
        ?: redditGalleryPath.matchEntire(path)?.groupValues?.get(1)
}

internal fun redditShareUrl(url: String): Boolean {
    val uri = redditUri(url) ?: return false
    return !uri.host.equals("redd.it", ignoreCase = true) && redditSharePath.matches(uri.path)
}

private fun canonicalRedditUrl(url: String, id: String): String {
    val path = redditUri(url)?.path.orEmpty()
    return if (redditPostPath.matches(path)) "https://www.reddit.com/${path.trim('/')}/"
    else "https://www.reddit.com/comments/$id/"
}

private fun redditPermalink(path: String?, fallback: String, id: String): String {
    val url = path?.let { value -> runCatching { URI(fallback).resolve(value).toString() }.getOrNull() }
    return if (url != null && redditPostId(url) == id) canonicalRedditUrl(url, id) else fallback
}

private fun webUri(url: String): URI? = runCatching { URI(url) }.getOrNull()?.takeIf {
    it.scheme.equals("https", ignoreCase = true) && it.host != null && it.userInfo == null && it.port in setOf(-1, 443)
}

private fun redditUri(url: String): URI? = webUri(url.replaceFirst(Regex("^http:", RegexOption.IGNORE_CASE), "https:"))
    ?.takeIf { it.host.lowercase() in redditPostHosts }
private fun JsonObject.obj(key: String) = get(key) as? JsonObject
private fun JsonObject.array(key: String) = get(key) as? JsonArray
private fun JsonObject.text(key: String) = (get(key) as? JsonPrimitive)?.contentOrNull

private val redditPostHosts = setOf("reddit.com", "www.reddit.com", "old.reddit.com", "new.reddit.com", "np.reddit.com", "m.reddit.com", "redd.it")
private val redditImageHosts = setOf("i.redd.it", "preview.redd.it", "external-preview.redd.it")
private val redditVideoHosts = setOf("v.redd.it", "i.redd.it", "preview.redd.it")
private val redditImageExtensions = setOf("jpg", "jpeg", "png", "gif", "webp", "avif")
private val redditPostPath = Regex("""/(?:[ru]/[a-z0-9_-]+/|user/[a-z0-9_-]+/)?comments/([a-z0-9]+)(?:/[^/]+)?/?""", RegexOption.IGNORE_CASE)
private val redditShortPath = Regex("""/([a-z0-9]+)/?""", RegexOption.IGNORE_CASE)
private val redditSharePath = Regex("""/(?:r/[a-z0-9_]+/)?s/[a-z0-9_-]+/?""", RegexOption.IGNORE_CASE)
private val redditGalleryPath = Regex("""/gallery/([a-z0-9]+)/?""", RegexOption.IGNORE_CASE)
private val redditUserPath = Regex("""/(?:u|user)/([a-z0-9_-]+)/?""", RegexOption.IGNORE_CASE)
private const val redditEmbedHost = "embed.reddit.com"
private const val redditUserAgent =
    "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Mobile Safari/537.36"
