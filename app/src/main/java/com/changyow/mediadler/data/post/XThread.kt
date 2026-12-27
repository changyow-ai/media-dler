package com.changyow.mediadler.data.post

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

internal fun xStatusUrl(id: String) = "https://x.com/i/status/$id"

internal data class ParsedXPost(
    val id: String,
    val root: SocialPost,
    val authorId: String? = null,
    val replyTo: String? = null,
    val expectedMedia: Int = 0,
    val textTruncated: Boolean = false,
    val handle: String? = null,
    val articleExpected: Boolean = false,
    val articleLink: String? = null,
    val article: ParsedXArticle? = null,
    val candidates: List<ParsedXPost> = emptyList(),
) {
    val complete: Boolean get() = !textTruncated && (!articleExpected || article != null) && root.media.size >= expectedMedia

    fun authorReplies(): List<ParsedXPost> {
        if (authorId == null) return emptyList()
        val byParent = candidates.filter { it.authorId == authorId && it.id != id }
            .groupBy(ParsedXPost::id).values.mapNotNull(::mergeXPosts).groupBy(ParsedXPost::replyTo)
        return buildList {
            var parent = id
            while (true) {
                val next = byParent[parent]?.singleOrNull() ?: break
                add(next)
                parent = next.id
            }
        }
    }

    fun toSocialPost(replies: List<ParsedXPost> = authorReplies()): SocialPost {
        val posts = listOf(this) + replies
        val articles = posts.mapNotNull { it.article?.document }.distinctBy(PostArticle::sourceUrl)
        val document = articles.firstOrNull()?.let { first ->
            first.copy(blocks = buildList {
                addAll(first.blocks)
                for (next in articles.drop(1)) {
                    add(PostArticleBlock.Text("# ${next.title.asArticleMarkdown()}\n\n來源：<${next.sourceUrl}>"))
                    addAll(next.blocks)
                }
            })
        }
        return root.copy(
            text = posts.map { it.root.text }.filter(String::isNotBlank).joinToString("\n\n"),
            media = posts.flatMap { it.root.media + it.article?.media.orEmpty() }.distinctBy(PostMedia::url),
            article = document,
        )
    }
}

internal fun mergeXPosts(posts: List<ParsedXPost>): ParsedXPost? {
    if (posts.size < 2) return posts.singleOrNull()
    val link = posts.firstNotNullOfOrNull(ParsedXPost::articleLink)
    val best = posts.maxWith(compareBy<ParsedXPost> { it.root.text.isNotBlank() && it.root.text != link }
        .thenBy { !it.textTruncated }.thenBy { it.root.text.length })
    return best.copy(
        root = best.root.copy(
            text = best.root.text.takeUnless { it == link }.orEmpty(),
            author = posts.firstNotNullOfOrNull { it.root.author },
            media = posts.map { it.root.media }.reduce(::mergeXMedia),
        ),
        authorId = posts.firstNotNullOfOrNull(ParsedXPost::authorId),
        replyTo = posts.firstNotNullOfOrNull(ParsedXPost::replyTo),
        handle = posts.firstNotNullOfOrNull(ParsedXPost::handle),
        expectedMedia = posts.maxOf(ParsedXPost::expectedMedia),
        articleExpected = posts.any(ParsedXPost::articleExpected),
        articleLink = link,
        article = posts.mapNotNull(ParsedXPost::article).maxByOrNull { it.media.size },
        candidates = posts.flatMap(ParsedXPost::candidates),
    )
}

private val xVideoId = Regex("""^/(?:ext_tw_video|amplify_video)/[0-9]+/""")

internal fun mergeXMedia(first: List<PostMedia>, second: List<PostMedia>): List<PostMedia> {
    val ordered = if (first.size >= second.size) first + second else second + first
    val selected = linkedMapOf<String, PostMedia>()
    for (media in ordered) {
        val uri = xVideoUri(media.url)
        val key = if (uri != null) xVideoId.find(uri.path)?.value ?: uri.path
        else media.url.substringBefore('?')
        val previous = selected[key]
        if (previous == null || previous.downloadWithYtDlp && !media.downloadWithYtDlp) selected[key] = media
    }
    return selected.values.toList()
}

internal fun parseFxTwitterPost(response: JsonObject, id: String): ParsedXPost? {
    if (response["code"] != JsonPrimitive(200)) return null
    val status = response.postObject("status") ?: return null
    if (status.postString("id") != id) return null
    val main = parseFxStatus(status) ?: return null
    val thread = response.postArray("thread").filterIsInstance<JsonObject>()
        .filter { it.postString("id") != id }.mapNotNull(::parseFxStatus)
    return main.copy(candidates = thread)
}

private fun parseFxStatus(status: JsonObject): ParsedXPost? {
    if (status.postString("type") != "status" || status.postString("provider") != "twitter") return null
    val id = status.postString("id")?.takeIf(xId::matches) ?: return null
    val text = (status["text"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
    val author = status.postObject("author")
    val handle = author?.postString("screen_name")
    val media = status.postObject("media") ?: return null
    val items = media.postArray("all").ifEmpty { media.postArray("photos") + media.postArray("videos") }
    val attachments = items.filterIsInstance<JsonObject>().mapNotNull(::xNativeMedia)
    val article = status.postObject("article")
    val articleLink = article?.postString("id")?.takeIf(xId::matches)?.let { "https://x.com/i/article/$it" }
    val source = xStatusUrl(id)
    val document = article?.let { parseXArticle(it, articleLink ?: source) }
    val player = status.postString("embed_card") == "player" && status.postObject("quote") == null
    val expected = if (items.isEmpty() && player) 1 else items.size
    if (text.isBlank() && expected == 0 && article == null) return null
    return ParsedXPost(
        id = id,
        root = SocialPost(
            source, text.takeUnless { it == articleLink }.orEmpty(),
            postAuthor(author?.postString("name"), handle), attachments,
        ),
        authorId = author?.postString("id")?.takeIf(xId::matches),
        replyTo = status.postObject("replying_to")?.postString("status"),
        expectedMedia = expected,
        handle = handle,
        articleExpected = article != null,
        articleLink = articleLink,
        article = document,
    )
}
