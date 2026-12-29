package com.changyow.mediadler.data.post

import com.changyow.mediadler.core.extract.ThreadsUrl
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Base64
import kotlinx.serialization.Serializable

data class SocialPost(
    val sourceUrl: String,
    val text: String,
    val author: String? = null,
    val media: List<PostMedia> = emptyList(),
    val article: PostArticle? = null,
    val entries: List<PostEntry> = emptyList(),
    val threadInterrupted: Boolean = false,
)

@Serializable
data class PostQuote(
    val sourceUrl: String?,
    val text: String,
    val author: String? = null,
    val publishedAt: String? = null,
)

data class PostEntry(
    val id: String,
    val sourceUrl: String?,
    val text: String,
    val author: String? = null,
    val publishedAt: String? = null,
    val replyTo: String? = null,
    val quote: PostQuote? = null,
    val media: List<PostMedia> = emptyList(),
    val article: PostArticle? = null,
    val articleMedia: List<PostMedia> = emptyList(),
)

internal fun threadPost(entries: List<PostEntry>, interrupted: Boolean = false): SocialPost {
    val root = entries.first()
    val articles = entries.mapNotNull(PostEntry::article)
    val document = articles.firstOrNull()?.let { first ->
        first.copy(blocks = buildList {
            addAll(first.blocks)
            for ((index, next) in articles.drop(1).withIndex()) {
                add(PostArticleBlock.Text(
                    "<a id=\"article-${index + 2}\"></a>\n\n# ${next.title.asArticleMarkdown()}\n\n來源：<${next.sourceUrl}>",
                ))
                addAll(next.blocks)
            }
        })
    }
    return SocialPost(
        sourceUrl = requireNotNull(root.sourceUrl),
        text = entries.map(PostEntry::text).filter(String::isNotBlank).joinToString("\n\n"),
        author = root.author,
        media = entries.flatMap { it.media + it.articleMedia },
        article = document,
        entries = entries,
        threadInterrupted = interrupted,
    )
}

internal val SocialPost.hasContent: Boolean
    get() = text.isNotBlank() || article != null || entries.any { it.quote != null }

internal fun postEntryLabel(index: Int): String = if (index == 0) "主貼" else "第 ${index + 1} 則"

internal fun interruptionLabel(count: Int): String = "串文讀取中斷，最後讀到第 $count 則"

internal val SocialPost.interruptionLabel: String?
    get() = if (threadInterrupted) interruptionLabel(entries.size) else null

private val postDateFormat = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm")

internal fun String.postDateLabel(): String = postDateFormat.format(Instant.parse(this).atZone(ZoneId.systemDefault()))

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

internal fun SocialPost.mediaSelection(excluded: IntArray): String =
    media.mapIndexed { index, item ->
        val kind = if (item.kind == PostMediaKind.IMAGE) 'I' else 'V'
        if (index in excluded) kind.lowercaseChar() else kind
    }.joinToString("") + ":v2:" + postFingerprint()

internal fun SocialPost.selectedAttachments(selection: String?): List<Boolean> {
    if (selection == null) return List(media.size) { true }
    val choices = selection.substringBefore(':')
    val fingerprint = selection.substringAfter(':', "")
    val expected = if (fingerprint.startsWith("v2:")) "v2:" + postFingerprint()
        else media.joinToString("\n") { it.url.substringBefore('?').substringBefore('#') }.fingerprint()
    check(fingerprint == expected && choices.length == media.size && media.indices.all { index ->
        when (choices[index].uppercaseChar()) {
            'I' -> media[index].kind == PostMediaKind.IMAGE
            'V' -> media[index].kind == PostMediaKind.VIDEO
            else -> false
        }
    }) { "貼文的媒體已變更，請再次分享貼文以確認備份項目" }
    return choices.map(Char::isUpperCase)
}

internal fun SocialPost.withMediaSelection(selection: String?): SocialPost =
    withSelectedAttachments(selectedAttachments(selection))

internal fun SocialPost.withSelectedAttachments(selected: List<Boolean>): SocialPost {
    if (entries.isNotEmpty()) {
        var index = 0
        return threadPost(entries.map { entry ->
            val attachments = entry.media.filter { selected[index++] }
            val inlineStart = index
            val article = entry.article?.let { item ->
                item.copy(blocks = item.blocks.filter { it !is PostArticleBlock.Media || selected[index++] })
            }
            entry.copy(
                media = attachments,
                article = article,
                articleMedia = entry.articleMedia.filterIndexed { offset, _ -> selected[inlineStart + offset] },
            )
        }, threadInterrupted)
    }
    return copy(media = media.filterIndexed { index, _ -> selected[index] })
}

private val temporaryParameters = setOf("signature", "sig", "token", "expires", "exp", "policy", "key-pair-id",
    "oh", "oe", "stp", "efg", "ig_cache_key", "ccb", "edm")

internal fun PostMedia.assetKey(): String {
    val link = url.substringBefore('#')
    val query = link.substringAfter('?', "").split('&').filterNot {
        val name = it.substringBefore('=').lowercase()
        name in temporaryParameters || name.startsWith("_nc_") || name.startsWith("x-amz-")
    }
    return "$kind:${link.substringBefore('?')}?${query.joinToString("&")}".fingerprint()
}

internal fun SocialPost.postFingerprint(): String = buildString {
    appendLine(sourceUrl)
    appendLine(text.fingerprint())
    if (entries.size > 1 || threadInterrupted || entries.singleOrNull()?.quote != null) {
        appendLine("thread:$threadInterrupted")
        for (entry in entries) {
            appendLine("${entry.id}:${entry.replyTo}:${entry.media.size}:${entry.articleMedia.size}")
            appendLine(entry.text.fingerprint())
            appendLine(entry.article?.sourceUrl)
            appendLine(entry.quote?.sourceUrl)
            appendLine(entry.quote?.text?.fingerprint())
        }
    }
    media.forEach { appendLine(it.assetKey()) }
    article?.let {
        appendLine(it.sourceUrl)
        appendLine(it.title.fingerprint())
        val keys = media.associate { item -> item.url to item.assetKey() }
        for (block in it.blocks) when (block) {
            is PostArticleBlock.Text -> appendLine("T" + block.markdown.fingerprint())
            is PostArticleBlock.Media -> appendLine("M" + keys.getValue(block.url))
        }
    }
}.fingerprint()

internal fun videoFingerprint(url: String): String {
    val host = postHttpsUri(url)?.host?.lowercase()
    val signed = host == "video.twimg.com" || host == "v.redd.it" ||
        host?.endsWith(".cdninstagram.com") == true || host?.endsWith(".fbcdn.net") == true
    return (if (signed) url.substringBefore('?') else url).substringBefore('#').fingerprint()
}

private fun String.fingerprint(): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(toByteArray(Charsets.UTF_8))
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
