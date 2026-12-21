package com.changyow.mediadler.data.post

import com.changyow.mediadler.core.extract.ThreadsUrl
import java.security.MessageDigest
import java.util.Base64

data class SocialPost(
    val sourceUrl: String,
    val text: String,
    val author: String? = null,
    val media: List<PostMedia> = emptyList(),
    val article: PostArticle? = null,
)

data class PostArticle(val sourceUrl: String, val title: String, val blocks: List<PostArticleBlock>)

sealed interface PostArticleBlock {
    data class Text(val markdown: String) : PostArticleBlock
    data class Media(val url: String) : PostArticleBlock
}

data class PostMedia(
    val url: String,
    val kind: PostMediaKind,
    val headers: Map<String, String> = emptyMap(),
    val mimeType: String? = null,
    val downloadWithYtDlp: Boolean = false,
    val thumbnailUrl: String? = null,
)

enum class PostMediaKind { IMAGE, VIDEO }

internal fun SocialPost.mediaSelection(excluded: IntArray): String? =
    if (excluded.isEmpty()) null else media.mapIndexed { index, item ->
        val kind = if (item.kind == PostMediaKind.IMAGE) 'I' else 'V'
        if (index in excluded) kind.lowercaseChar() else kind
    }.joinToString("") + ":" + mediaSelectionFingerprint()

internal fun SocialPost.withMediaSelection(selection: String?): SocialPost {
    if (selection == null) return this
    val choices = selection.substringBefore(':')
    check(selection.substringAfter(':', "") == mediaSelectionFingerprint() && choices.length == media.size && media.indices.all { index ->
        when (choices[index].uppercaseChar()) {
            'I' -> media[index].kind == PostMediaKind.IMAGE
            'V' -> media[index].kind == PostMediaKind.VIDEO
            else -> false
        }
    }) { "貼文的媒體已變更，請再次分享貼文以確認備份項目" }
    return copy(media = media.filterIndexed { index, _ -> choices[index].isUpperCase() })
}

private fun SocialPost.mediaSelectionFingerprint(): String {
    // Ignore signed query strings. A changed asset path or order needs a fresh preview.
    val assets = media.joinToString("\n") { it.url.substringBefore('?').substringBefore('#') }
    return assetFingerprint(assets)
}

internal fun videoFingerprint(url: String): String {
    val host = postHttpsUri(url)?.host?.lowercase()
    val signed = host == "video.twimg.com" || host == "v.redd.it" ||
        host?.endsWith(".cdninstagram.com") == true || host?.endsWith(".fbcdn.net") == true
    return assetFingerprint((if (signed) url.substringBefore('?') else url).substringBefore('#'))
}

private fun assetFingerprint(assets: String): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(assets.toByteArray(Charsets.UTF_8))
    return Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
}

fun interface PostExtractor {
    suspend fun extract(url: String): SocialPost
}

internal enum class SocialPostPlatform(val label: String) {
    THREADS("Threads"), INSTAGRAM("Instagram"), X("X"), REDDIT("Reddit");

    companion object {
        fun fromUrl(url: String): SocialPostPlatform? {
            // A posted URL also has to fit in WorkManager's persisted input.
            if (url.toByteArray().size > 4_096) return null
            return when {
                ThreadsUrl.isSupported(url) -> THREADS
                InstagramPostExtractor.isSupported(url) -> INSTAGRAM
                XPostExtractor.isSupported(url) -> X
                redditPostId(url) != null || redditShareUrl(url) -> REDDIT
                else -> null
            }
        }
    }
}
