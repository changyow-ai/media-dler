package com.changyow.mediadler.data.post

import com.changyow.mediadler.core.extract.ThreadsUrl

data class SocialPost(
    val sourceUrl: String,
    val text: String,
    val author: String? = null,
    val media: List<PostMedia> = emptyList(),
)

data class PostMedia(
    val url: String,
    val kind: PostMediaKind,
    val headers: Map<String, String> = emptyMap(),
    val mimeType: String? = null,
    val downloadWithYtDlp: Boolean = false,
)

enum class PostMediaKind { IMAGE, VIDEO }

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
