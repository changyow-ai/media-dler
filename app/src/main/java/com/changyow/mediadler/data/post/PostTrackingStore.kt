package com.changyow.mediadler.data.post

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.changyow.mediadler.core.extract.ThreadsUrl
import java.time.Duration
import java.time.ZonedDateTime
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.transformLatest
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

private val Context.postTrackingDataStore by preferencesDataStore(name = "post-tracking")

internal fun postSourceKey(url: String): String {
    ThreadsUrl.postCode(url)?.let { return "threads:$it" }
    (xPostId(url) ?: xArticlePostId(url))?.let { return "x:$it" }
    redditPostId(url)?.let { return "reddit:$it" }
    return instagramPermalink(url) ?: url
}

internal enum class PostLifetime(val label: String, val duration: Duration) {
    DAY("暫存 24 小時", Duration.ofDays(1)),
    THREE_DAYS("暫存 3 天", Duration.ofDays(3)),
    WEEK("暫存一週", Duration.ofDays(7)),
}

@Serializable
internal data class PostLink(val sourceUrl: String, val platform: String, val title: String)

private fun SocialPost.link(platform: String) = PostLink(
    sourceUrl,
    platform,
    listOfNotNull(author, article?.title ?: text.trim()).filter(String::isNotBlank)
        .joinToString(" · ").ifBlank { sourceUrl }.take(160),
)

@Serializable
internal data class SharedPost(val link: PostLink, val sharedAt: Long, val excerpt: String = "")

private const val EXCERPT_LIMIT = 1200

private fun SocialPost.digestExcerpt(): String = buildString {
    fun appendPart(raw: String) {
        val part = raw.postAnalysisText()
        if (part.isBlank()) return
        if (isNotEmpty()) appendLine()
        append(part.take((EXCERPT_LIMIT - length).coerceAtLeast(0)))
    }
    appendPart(text)
    if (article != null && length < EXCERPT_LIMIT) {
        appendPart(article.title)
        for (block in article.blocks) {
            if (length >= EXCERPT_LIMIT) break
            if (block is PostArticleBlock.Text) appendPart(block.markdown.unescapePostMarkdown())
        }
    }
}.trimEnd().dropLastWhile(Char::isHighSurrogate)

@Serializable
internal data class TemporaryPost(val link: PostLink, val expiresAt: Long)

@Serializable
internal data class PostTracking(
    val enabledSince: Long? = null,
    val today: Map<String, SharedPost> = emptyMap(),
    val later: Map<String, TemporaryPost> = emptyMap(),
) {
    fun active(now: ZonedDateTime): PostTracking {
        val midnight = now.toLocalDate().atStartOfDay(now.zone).toInstant().toEpochMilli()
        val tomorrow = nextMidnight(now)
        val current = now.toInstant().toEpochMilli()
        return copy(
            today = today.filterValues { it.sharedAt in midnight until tomorrow },
            later = later.filterValues { it.expiresAt > current },
        )
    }

    fun nextExpiry(now: ZonedDateTime): Long? = listOfNotNull(
        if (today.isNotEmpty()) nextMidnight(now) else null,
        later.values.minOfOrNull { it.expiresAt },
    ).minOrNull()

    private fun nextMidnight(now: ZonedDateTime) =
        now.toLocalDate().plusDays(1).atStartOfDay(now.zone).toInstant().toEpochMilli()
}

internal class PostTrackingStore(
    private val storage: DataStore<Preferences>,
    private val now: () -> ZonedDateTime = { ZonedDateTime.now() },
) {
    constructor(context: Context) : this(context.postTrackingDataStore)

    private val key = stringPreferencesKey("posts")

    @OptIn(ExperimentalCoroutinesApi::class)
    val posts: Flow<PostTracking> = storage.data.transformLatest { preferences ->
        val saved = preferences.readPosts()
        val current = now()
        val active = saved.active(current)
        if (active == saved) {
            emit(active)
            val deadline = active.nextExpiry(current) ?: return@transformLatest
            delay(deadline - current.toInstant().toEpochMilli())
        }
        update { it }
    }

    suspend fun setEnabled(enabled: Boolean) {
        val since = now().toInstant().toEpochMilli()
        update { state ->
            if (enabled) state.copy(enabledSince = state.enabledSince ?: since)
            else state.copy(enabledSince = null, today = emptyMap())
        }
    }

    suspend fun recordShare(post: SocialPost, platform: String, sharedAt: Long) {
        update { state ->
            if (state.enabledSince == null || sharedAt < state.enabledSince) return@update state
            val id = postSourceKey(post.sourceUrl)
            val existing = state.today[id]
            if (existing != null && (existing.excerpt.isNotBlank() || existing.sharedAt > sharedAt)) return@update state
            val excerpt = post.digestExcerpt()
            val share = existing?.copy(excerpt = excerpt) ?: SharedPost(post.link(platform), sharedAt, excerpt)
            state.copy(today = state.today + (id to share))
        }
    }

    suspend fun save(post: SocialPost, platform: String, lifetime: PostLifetime) {
        val expiresAt = now().toInstant().plus(lifetime.duration).toEpochMilli()
        val entry = TemporaryPost(post.link(platform), expiresAt)
        update { it.copy(later = it.later + (postSourceKey(post.sourceUrl) to entry)) }
    }

    private fun Preferences.readPosts(): PostTracking = this[key]?.let { Json.decodeFromString<PostTracking>(it) }
        ?: PostTracking()

    private suspend fun update(transform: (PostTracking) -> PostTracking) {
        storage.edit { preferences ->
            val stored = preferences.readPosts()
            val current = now()
            val next = transform(stored.active(current)).active(current)
            if (stored != next) preferences[key] = Json.encodeToString(next)
        }
    }
}
