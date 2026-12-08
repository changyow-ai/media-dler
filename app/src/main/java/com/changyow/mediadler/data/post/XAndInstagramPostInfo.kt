package com.changyow.mediadler.data.post

import com.changyow.mediadler.core.extract.YtDlpInfoParser
import com.changyow.mediadler.core.model.MediaItem
import java.net.URI
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

internal typealias PostInfoReader = suspend (String) -> Result<String>

internal const val POST_BROWSER_AGENT =
    "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Mobile Safari/537.36"

internal fun JsonObject.postObject(key: String): JsonObject? = this[key] as? JsonObject

internal fun JsonObject.postArray(key: String): List<JsonElement> = (this[key] as? JsonArray).orEmpty()

internal fun JsonObject.postString(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

internal fun postJsonObject(json: String): JsonObject? =
    runCatching { Json.parseToJsonElement(json) as? JsonObject }.getOrNull()

internal fun postNestedObjects(root: JsonElement): Sequence<JsonObject> = sequence {
    val pending = ArrayDeque<JsonElement>()
    pending.add(root)
    while (pending.isNotEmpty()) {
        when (val element = pending.removeLast()) {
            is JsonObject -> {
                yield(element)
                pending.addAll(element.values)
            }
            is JsonArray -> pending.addAll(element)
            is JsonPrimitive -> Unit
        }
    }
}

internal fun postHttpsUri(url: String): URI? = runCatching { URI(url) }.getOrNull()?.takeIf {
    it.scheme.equals("https", ignoreCase = true) && it.host != null && it.userInfo == null &&
        (it.port == -1 || it.port == 443)
}

internal fun postImageMime(url: String): String? {
    val extension = postHttpsUri(url)?.path?.substringAfterLast('.', "")?.lowercase()
    return when (extension) {
        "jpg", "jpeg" -> "image/jpeg"
        "png", "webp", "gif", "heic", "heif", "bmp", "avif" -> "image/$extension"
        else -> null
    }
}

internal fun postAuthor(name: String?, handle: String?): String? {
    val displayName = name?.trim()?.takeIf(String::isNotEmpty)
    val account = handle?.trim()?.removePrefix("@")?.takeIf(String::isNotEmpty)
    return when {
        account == null -> displayName
        displayName == null || displayName.equals(account, ignoreCase = true) -> "@$account"
        else -> "$displayName (@$account)"
    }
}

internal suspend fun <T> recoverPostExtraction(block: suspend () -> T): T? = try {
    block()
} catch (e: CancellationException) {
    throw e
} catch (_: Exception) {
    null
}

internal suspend fun readYtDlpPost(reader: PostInfoReader?, url: String): SocialPost? =
    recoverPostExtraction {
        val json = reader?.invoke(url)?.getOrThrow() ?: return@recoverPostExtraction null
        val root = postJsonObject(json) ?: return@recoverPostExtraction null
        val text = root.postString("description").orEmpty()
        val uploaderId = root.postString("uploader_id")
        val account = if (root.postString("extractor_key") == "Instagram") {
            root.postString("channel") ?: uploaderId?.takeUnless { it.all(Char::isDigit) }
        } else {
            uploaderId ?: root.postString("channel_id")
        }
        val author = postAuthor(
            root.postString("uploader") ?: root.postString("channel"),
            account,
        )
        val items = YtDlpInfoParser.parse(json, url)
        val uniquePages = items.groupingBy { it.source.pageUrl }.eachCount()
        val media = items.mapNotNull { item ->
            val page = item.source.pageUrl.takeIf { uniquePages[it] == 1 && postHttpsUri(it) != null }
            item.postMedia(page)?.copy(thumbnailUrl = item.thumbnailUrl)
        }.distinctBy(PostMedia::url)
        SocialPost(sourceUrl = url, text = text, author = author, media = media)
            .takeIf { it.text.isNotBlank() || it.media.isNotEmpty() }
    }

private fun MediaItem.postMedia(uniquePage: String?): PostMedia? {
    if (isImage) {
        val resource = formats.firstNotNullOfOrNull { it.resource?.takeIf { resource -> postHttpsUri(resource.url) != null } }
            ?: return null
        return PostMedia(resource.url, PostMediaKind.IMAGE, resource.httpHeaders, postImageMime(resource.url))
    }

    if (formats.none { it.hasVideo }) return null
    val hasAudio = formats.any { it.hasAudio }
    val videos = formats.filter { it.hasVideo }.sortedByDescending { it.height ?: 0 }
    for (format in videos) {
        val resource = format.resource ?: continue
        val uri = postHttpsUri(resource.url) ?: continue
        if (uri.path.endsWith(".mp4", ignoreCase = true) && (format.hasAudio || !hasAudio)) {
            return PostMedia(resource.url, PostMediaKind.VIDEO, resource.httpHeaders, "video/mp4")
        }
    }

    if (uniquePage != null) return PostMedia(uniquePage, PostMediaKind.VIDEO, downloadWithYtDlp = true)
    for (format in videos) {
        val resource = format.resource ?: continue
        val uri = postHttpsUri(resource.url) ?: continue
        if (uri.path.endsWith(".m3u8", ignoreCase = true) || uri.path.endsWith(".mpd", ignoreCase = true)) {
            return PostMedia(resource.url, PostMediaKind.VIDEO, resource.httpHeaders, downloadWithYtDlp = true)
        }
    }
    return null
}
