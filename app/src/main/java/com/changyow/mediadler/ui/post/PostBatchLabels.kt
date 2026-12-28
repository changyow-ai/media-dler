package com.changyow.mediadler.ui.post

import android.content.Context
import com.changyow.mediadler.appContainer
import com.changyow.mediadler.data.post.POST_ARTICLE_MARKDOWN_NAME
import com.changyow.mediadler.data.post.PostLabels
import com.changyow.mediadler.data.post.PostMarkdownDocument
import com.changyow.mediadler.data.post.PostMetadata
import com.changyow.mediadler.data.post.metadata
import com.changyow.mediadler.data.post.postLabelText
import com.changyow.mediadler.data.post.readPostMarkdown
import com.changyow.mediadler.data.post.suggestPostLabels
import com.changyow.mediadler.data.post.toDocument
import java.io.InputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

private suspend fun PostMarkdownDocument.labelInput(openArticle: () -> InputStream?): String {
    val article = if (articleTitle == null) null else openArticle()?.let {
        readPostMarkdown(it, POST_ARTICLE_MARKDOWN_NAME, images = null) { null }
    }
    return postLabelText(this, article)
}

internal suspend fun Context.suggestLabels(
    document: PostMarkdownDocument,
    current: PostLabels,
    openArticle: () -> InputStream?,
): PostLabels = withContext(Dispatchers.IO) {
    val settings = appContainer.settingsRepository.settings.first()
    val profile = checkNotNull(settings.postProfile) { "請先設定貼文整理的 OpenAI 金鑰與模型" }
    suggestPostLabels(profile, settings.postAi, document.labelInput(openArticle), appContainer.postEdits.vocabulary(), current)
}

internal suspend fun Context.fillMissingPostLabels(
    locations: List<ArchiveLocation>,
    generate: suspend (text: String, known: List<String>, current: PostLabels) -> PostLabels,
    progress: (Int) -> Unit,
): Int = withContext(Dispatchers.IO) {
    val store = appContainer.postArchives
    val edits = appContainer.postEdits
    val known = edits.vocabulary().toMutableSet()
    var failed = 0
    for ((index, location) in locations.withIndex()) {
        ensureActive()
        try {
            val current: PostLabels
            val text: String
            val original: PostMetadata
            when (location) {
                is ArchiveLocation.Managed -> {
                    val archive = checkNotNull(store.load(location.id))
                    current = archive.labels
                    if (!current.needsLabels) continue
                    original = PostMetadata(archive.note, archive.category, current)
                    text = archive.toDocument(store, appContainer.postArchivePublisher).labelInput {
                        store.articleMarkdownFile(location.id)?.inputStream()
                    }
                }
                is ArchiveLocation.External -> {
                    val source = location.document
                    val input = checkNotNull(contentResolver.openInputStream(source.markdownUri))
                    val post = readPostMarkdown(input, "${source.title}.md", images = null) { null }
                    require(post.sourceUrl == source.sourceUrl && post.sourceUrl != null)
                    original = edits.external(source.markdownUri) ?: post.metadata
                    current = original.labels
                    if (!current.needsLabels) continue
                    text = post.labelInput { source.articleUri?.let(contentResolver::openInputStream) }
                }
            }
            val suggestion = generate(text, known.toList(), current)
            ensureActive()
            fun fill(metadata: PostMetadata) = metadata.copy(labels = metadata.labels.fillMissing(suggestion))
            val saved = when (location) {
                is ArchiveLocation.Managed -> store.updateMetadata(location.id, ::fill)
                is ArchiveLocation.External -> edits.updateExternal(location.document.markdownUri, original, ::fill)
            }
            known.addAll(saved.labels.tags)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            ensureActive()
            failed++
        } finally {
            progress(index + 1)
        }
    }
    failed
}
