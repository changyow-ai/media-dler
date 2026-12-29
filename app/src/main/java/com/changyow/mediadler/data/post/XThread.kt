package com.changyow.mediadler.data.post

import java.time.DateTimeException
import java.time.Instant
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

internal fun xStatusUrl(id: String) = "https://x.com/i/status/$id"

private val xDate = DateTimeFormatter.ofPattern("EEE MMM dd HH:mm:ss Z uuuu", Locale.ENGLISH)

internal fun JsonObject.xPublishedAt(): String? {
    val seconds = postString("created_timestamp")?.toLongOrNull()?.takeIf { it in 1..Instant.MAX.epochSecond }
    val date = postString("created_at")
    return try {
        when {
            seconds != null -> Instant.ofEpochSecond(seconds)
            date == null -> null
            date.firstOrNull()?.isDigit() == true -> Instant.parse(date)
            else -> OffsetDateTime.parse(date, xDate).toInstant()
        }?.toString()
    } catch (_: DateTimeException) {
        null
    }
}

private val trailingUrl = Regex("""https?://\S+\s*$""")

internal fun String.withoutQuoteLink(quote: PostQuote?): String {
    val quotedSource = quote?.sourceUrl ?: return this
    val link = trailingUrl.find(this) ?: return this
    return if (xPostId(link.value.trimEnd()) == xPostId(quotedSource)) take(link.range.first).trimEnd() else this
}

internal data class ParsedXPost(
    val id: String,
    val root: SocialPost,
    val authorId: String? = null,
    val replyTo: String? = null,
    val publishedAt: String? = null,
    val quote: PostQuote? = null,
    val threadId: String? = null,
    val expectedMedia: Int = 0,
    val expectedPhotos: Int = 0,
    val textTruncated: Boolean = false,
    val handle: String? = null,
    val articleExpected: Boolean = false,
    val articleLink: String? = null,
    val article: ParsedXArticle? = null,
    val candidates: List<ParsedXPost> = emptyList(),
) {
    val readable: Boolean get() = (!articleExpected || article != null) && root.media.size >= expectedMedia &&
        (root.text.isNotBlank() || root.media.isNotEmpty() || article != null || quote != null)

    val complete: Boolean get() = readable && !textTruncated

    private fun entry() = PostEntry(
        id, root.sourceUrl, root.text, root.author, publishedAt, replyTo, quote, root.media,
        article?.document, article?.media.orEmpty(),
    )

    inline fun toSocialPost(resolve: (ParsedXPost) -> ParsedXPost? = { it }): SocialPost {
        val entries = mutableListOf(entry())
        if (authorId == null || textTruncated) return threadPost(entries, textTruncated)
        val replies = candidates.filter { it.authorId == authorId && it.id != id }
            .groupBy(ParsedXPost::id).values.mapNotNull(::mergeXPosts)
        val byParent = replies.groupBy(ParsedXPost::replyTo)
        while (true) {
            val next = byParent[entries.last().id] ?: break
            val reply = next.singleOrNull()?.let(resolve)
            if (reply == null || !reply.complete) return threadPost(entries, interrupted = true)
            entries.add(reply.entry())
        }
        val gap = replies.any { reply ->
            reply.threadId == id && reply.replyTo != null && reply.replyTo != id && candidates.none { it.id == reply.replyTo }
        }
        return threadPost(entries, gap)
    }
}

internal fun mergeXPosts(posts: List<ParsedXPost>): ParsedXPost? {
    if (posts.size < 2) return posts.singleOrNull()
    val link = posts.firstNotNullOfOrNull(ParsedXPost::articleLink)
    val quotes = posts.mapNotNull(ParsedXPost::quote)
    val quote = quotes.maxByOrNull { it.text.length }?.let { longest ->
        val copies = quotes.filter { it.sourceUrl == longest.sourceUrl }
        longest.copy(
            author = copies.firstNotNullOfOrNull(PostQuote::author),
            publishedAt = copies.firstNotNullOfOrNull(PostQuote::publishedAt),
        )
    }
    val best = posts.maxWith(compareBy<ParsedXPost> { it.root.text.isNotBlank() && it.root.text != link }
        .thenBy { !it.textTruncated }.thenBy { it.root.text.length })
    return best.copy(
        root = best.root.copy(
            text = best.root.text.takeUnless { it == link }.orEmpty().withoutQuoteLink(quote),
            author = posts.firstNotNullOfOrNull { it.root.author },
            media = posts.map { it.root.media }.reduce(::mergeXMedia),
        ),
        authorId = posts.firstNotNullOfOrNull(ParsedXPost::authorId),
        replyTo = posts.firstNotNullOfOrNull(ParsedXPost::replyTo),
        handle = posts.firstNotNullOfOrNull(ParsedXPost::handle),
        publishedAt = posts.firstNotNullOfOrNull(ParsedXPost::publishedAt),
        quote = quote,
        threadId = posts.firstNotNullOfOrNull(ParsedXPost::threadId),
        expectedMedia = posts.maxOf(ParsedXPost::expectedMedia),
        expectedPhotos = posts.maxOf(ParsedXPost::expectedPhotos),
        articleExpected = posts.any(ParsedXPost::articleExpected),
        articleLink = link,
        article = posts.mapNotNull(ParsedXPost::article).maxByOrNull { it.media.size },
        candidates = posts.flatMap(ParsedXPost::candidates),
    )
}

private val xVideoId = Regex("""^/(?:ext_tw_video|amplify_video)/[0-9]+/""")

internal fun mergeXMedia(first: List<PostMedia>, second: List<PostMedia>): List<PostMedia> {
    val selected = linkedMapOf<Pair<String, Int>, PostMedia>()
    for (copy in listOf(first, second).sortedByDescending { it.size }) {
        val counts = mutableMapOf<String, Int>()
        for (media in copy) {
            val uri = xVideoUri(media.url)
            val key = if (uri != null) xVideoId.find(uri.path)?.value ?: uri.path
            else media.url.substringBefore('?')
            val occurrence = counts.getOrDefault(key, 0)
            counts[key] = occurrence + 1
            val slot = key to occurrence
            val previous = selected[slot]
            if (previous == null || previous.downloadWithYtDlp && !media.downloadWithYtDlp) selected[slot] = media
        }
    }
    return selected.values.toList()
}

internal fun parseFxTwitterPost(response: JsonObject, id: String): ParsedXPost? {
    if (response["code"] != JsonPrimitive(200)) return null
    val status = response.postObject("status") ?: return null
    if (status.postString("id") != id || status.postString("type") != "status") return null
    val main = parseFxStatus(status) ?: return null
    val thread = response.postArray("thread").filterIsInstance<JsonObject>()
        .filter { it.postString("id") != id }.mapNotNull(::parseFxStatus)
    return main.copy(candidates = thread)
}

private fun parseFxStatus(status: JsonObject): ParsedXPost? {
    if (status.postString("provider") != "twitter") return null
    val id = status.postString("id")?.takeIf(xId::matches) ?: return null
    val source = xStatusUrl(id)
    val author = status.postObject("author")
    val authorId = author?.postString("id")?.takeIf(xId::matches)
    val replyTo = status.postObject("replying_to")?.postString("status")?.takeIf(xId::matches)
    when (status.postString("type")) {
        "tombstone" -> return ParsedXPost(id, SocialPost(source, ""), authorId, replyTo)
        "status" -> Unit
        else -> return null
    }
    val text = (status["text"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
    val handle = author?.postString("screen_name")
    val media = status.postObject("media") ?: return null
    val items = media.postArray("all").ifEmpty { media.postArray("photos") + media.postArray("videos") }
    val native = items.filterIsInstance<JsonObject>()
    val attachments = native.mapNotNull(::xNativeMedia)
    val article = status.postObject("article")
    val articleLink = article?.postString("id")?.takeIf(xId::matches)?.let { "https://x.com/i/article/$it" }
    val document = article?.let { parseXArticle(it, articleLink ?: source) }
    val quote = status.postObject("quote")?.let { quoted ->
        val quoteId = quoted.postString("id")?.takeIf(xId::matches) ?: return@let null
        val user = quoted.postObject("author")
        PostQuote(
            xStatusUrl(quoteId), quoted.postString("text").orEmpty(),
            postAuthor(user?.postString("name"), user?.postString("screen_name")), quoted.xPublishedAt(),
        )
    }
    val player = status.postString("embed_card") == "player" && status.postObject("quote") == null
    val expected = if (items.isEmpty() && player) 1 else items.size
    if (text.isBlank() && expected == 0 && article == null && quote == null) return null
    return ParsedXPost(
        id = id,
        root = SocialPost(
            source, text.takeUnless { it == articleLink }.orEmpty().withoutQuoteLink(quote),
            postAuthor(author?.postString("name"), handle), attachments,
        ),
        authorId = authorId,
        replyTo = replyTo,
        publishedAt = status.xPublishedAt(),
        quote = quote,
        expectedMedia = expected,
        expectedPhotos = native.count { it.postString("type") == "photo" },
        handle = handle,
        articleExpected = article != null,
        articleLink = articleLink,
        article = document,
    )
}
