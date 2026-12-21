package com.changyow.mediadler.data.post

import com.changyow.mediadler.data.web.SitePageClient
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject

internal class InstagramPostExtractor(
    private val pages: SitePageClient = SitePageClient(maxChars = 4 * 1024 * 1024),
    private val fetchInfo: PostInfoReader? = null,
) : PostExtractor {
    override suspend fun extract(url: String): SocialPost {
        val permalink = requireNotNull(instagramPermalink(url)) { "無法辨識 Instagram 貼文連結" }
        val requestedCode = instagramPostCode(permalink)
        val page = recoverPostExtraction {
            pages.read(permalink, "Instagram", POST_BROWSER_AGENT, allowed = { target ->
                instagramPermalink(target) != null &&
                    (requestedCode == null || instagramPostCode(target) == requestedCode)
            })
        }
        val source = page?.let { instagramPermalink(it.url) } ?: permalink
        val code = instagramPostCode(source)
        val parsed = if (page != null && code != null) parseInstagramPost(page.html, source, code) else null
        if (parsed != null && parsed.captionKnown && parsed.post.media.size == parsed.mediaCount) {
            return parsed.post
        }

        val fallback = readYtDlpPost(fetchInfo, source)
        val primary = parsed?.post
        val media = listOfNotNull(primary?.media, fallback?.media).maxByOrNull { it.size }.orEmpty()
        check(media.isNotEmpty() && media.size >= (parsed?.mediaCount ?: 1)) {
            "無法取得 Instagram 貼文的完整圖片或影片。請確認貼文可公開瀏覽後再試。"
        }
        val metadata = if (page != null && code != null) instagramPageMetadata(page.html, code) else null
        return SocialPost(
            sourceUrl = source,
            text = if (parsed?.captionKnown == true) primary?.text.orEmpty()
            else fallback?.text?.takeIf(String::isNotBlank) ?: metadata?.caption.orEmpty(),
            author = primary?.author ?: fallback?.author ?: metadata?.author,
            media = media,
        )
    }

    companion object {
        fun isSupported(url: String): Boolean = instagramPermalink(url) != null
    }
}

internal data class ParsedInstagramPost(val post: SocialPost, val captionKnown: Boolean, val mediaCount: Int)

internal fun parseInstagramPost(html: String, source: String, code: String): ParsedInstagramPost? {
    val media = postJsonScripts(html).flatMap(::postNestedObjects).firstOrNull { node ->
        (node.postString("code") ?: node.postString("shortcode")) == code &&
            instagramMediaType(node) != null
    } ?: return null
    val carousel = instagramMediaType(media) == 8
    val children = if (carousel) {
        val graphEdges = media.postObject("edge_sidecar_to_children")?.postArray("edges").orEmpty()
        media.postArray("carousel_media").mapNotNull { it as? JsonObject }.ifEmpty {
            graphEdges.mapNotNull { (it as? JsonObject)?.postObject("node") }
        }
    } else {
        listOf(media)
    }
    val attachments = children.mapNotNull(::instagramMedia)
    val expected = maxOf(children.size, media.postString("carousel_media_count")?.toIntOrNull() ?: 1)
    val graphCaption = media.postObject("edge_media_to_caption")
    val caption = media.postObject("caption")?.postString("text")
        ?: graphCaption?.postArray("edges")?.firstNotNullOfOrNull { edge ->
            (edge as? JsonObject)?.postObject("node")?.postString("text")
        }
    val captionKnown = caption != null || media["caption"] == JsonNull || graphCaption != null
    val author = media.postObject("user") ?: media.postObject("owner")
    return ParsedInstagramPost(
        post = SocialPost(
            sourceUrl = source,
            text = caption.orEmpty(),
            author = postAuthor(author?.postString("full_name"), author?.postString("username")),
            media = attachments,
        ),
        captionKnown = captionKnown,
        mediaCount = expected,
    )
}

private val instagramPostPath = Regex("""^/(?:[\w.]+/)?(?:p|reel|reels|tv)/([A-Za-z0-9_-]{1,64})(?:/embed(?:/captioned)?)?/?$""")
private val instagramSharePath = Regex("""^/share/(?:p/|reel/)?[A-Za-z0-9_-]{1,64}/?$""")
private val instagramHosts = setOf("instagram.com", "www.instagram.com", "m.instagram.com")
private val instagramMediaHeaders = mapOf("Referer" to "https://www.instagram.com/", "User-Agent" to POST_BROWSER_AGENT)
private val instagramMetaAuthor = Regex("""^(.*?)\s+\(@([\w.]+)\)""")

private data class InstagramPageMetadata(val caption: String?, val author: String?)

private fun instagramPageMetadata(html: String, code: String): InstagramPageMetadata? {
    val metadata = postHtmlMetadata(html)
    val canonical = metadata["og:url"]?.let(::instagramPermalink) ?: return null
    if (instagramPostCode(canonical) != code) return null
    val description = metadata["og:description"]
    val caption = description?.substringAfter(": \"", "")?.takeIf { it.endsWith('"') }?.dropLast(1)
    val author = metadata["twitter:title"]?.let(instagramMetaAuthor::find)?.destructured?.let { (name, handle) ->
        postAuthor(name, handle)
    }
    return InstagramPageMetadata(caption, author)
}

internal fun instagramPermalink(url: String): String? {
    val secure = if (url.startsWith("http://", ignoreCase = true)) "https://${url.substring(7)}" else url
    val uri = postHttpsUri(secure)?.takeIf { it.host.lowercase() in instagramHosts } ?: return null
    if (instagramSharePath.matches(uri.path)) return "https://www.instagram.com${uri.path}"
    val code = instagramPostPath.matchEntire(uri.path)?.groupValues?.get(1) ?: return null
    return "https://www.instagram.com/p/$code/"
}

private fun instagramPostCode(url: String): String? {
    val path = postHttpsUri(url)?.path?.takeUnless(instagramSharePath::matches) ?: return null
    return instagramPostPath.matchEntire(path)?.groupValues?.get(1)
}

private fun instagramMediaType(node: JsonObject): Int? = node.postString("media_type")?.toIntOrNull()
    ?: when (node.postString("__typename")) {
        "XIGPolarisImageMedia", "GraphImage" -> 1
        "XIGPolarisVideoMedia", "GraphVideo" -> 2
        "XIGPolarisCarouselMedia", "GraphSidecar" -> 8
        else -> when {
            node.postString("is_video") == "true" -> 2
            node.postString("is_video") == "false" -> 1
            else -> null
        }
    }

private fun instagramMedia(node: JsonObject): PostMedia? = when (instagramMediaType(node)) {
    1 -> {
        val url = instagramVariant(node.postObject("image_versions2")?.postArray("candidates").orEmpty())
            ?: instagramCdnUrl(node.postString("display_url"))
            ?: instagramCdnUrl(node.postString("display_src"))
        url?.let { PostMedia(it, PostMediaKind.IMAGE, instagramMediaHeaders, postImageMime(it)) }
    }
    2 -> {
        val url = instagramVariant(node.postArray("video_versions"))
            ?: instagramCdnUrl(node.postString("video_url"))
        val thumbnail = instagramVariant(node.postObject("image_versions2")?.postArray("candidates").orEmpty())
            ?: instagramCdnUrl(node.postString("display_url"))
        url?.let { PostMedia(it, PostMediaKind.VIDEO, instagramMediaHeaders, "video/mp4", thumbnailUrl = thumbnail) }
    }
    else -> null
}

private fun instagramVariant(variants: List<JsonElement>): String? = variants
    .mapNotNull { it as? JsonObject }
    .mapNotNull { variant ->
        val url = instagramCdnUrl(variant.postString("url")) ?: return@mapNotNull null
        val width = variant.postString("width")?.toLongOrNull() ?: 0L
        val height = variant.postString("height")?.toLongOrNull() ?: 0L
        url to width * height
    }
    .maxByOrNull { (_, area) -> area }?.first

private fun instagramCdnUrl(url: String?): String? {
    val host = url?.let(::postHttpsUri)?.host?.lowercase() ?: return null
    return url.takeIf { host.endsWith(".cdninstagram.com") || host.endsWith(".fbcdn.net") }
}
