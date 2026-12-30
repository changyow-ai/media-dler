package com.changyow.mediadler.ui.post

import android.content.Context
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import com.changyow.mediadler.appContainer
import com.changyow.mediadler.data.post.POST_ARTICLE_MARKDOWN_NAME
import com.changyow.mediadler.data.post.PostArchive
import com.changyow.mediadler.data.post.PostMarkdownSection
import com.changyow.mediadler.data.post.SocialPostPlatform
import com.changyow.mediadler.data.post.articleHeading
import com.changyow.mediadler.data.post.articleText
import com.changyow.mediadler.data.post.readPostMarkdown
import com.changyow.mediadler.data.post.unescapePostMarkdown
import com.changyow.mediadler.data.semantic.E5Encoder
import com.changyow.mediadler.data.semantic.SemanticHit
import com.changyow.mediadler.data.semantic.SemanticIndex
import com.changyow.mediadler.data.semantic.SemanticPassage
import com.changyow.mediadler.data.semantic.semanticPassages
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal data class SemanticState(
    val hits: List<SemanticHit> = emptyList(),
    val progress: String? = null,
    val confirmDownload: (() -> Unit)? = null,
) {
    val loading: Boolean get() = progress != null
}

internal fun List<SemanticHit>.relatedPassages(): List<SemanticHit> {
    val best = firstOrNull() ?: return emptyList()
    val cutoff = maxOf(0.5f, best.score * 0.95f)
    return take(5).takeWhile { it.score >= cutoff }
}

internal class SemanticSearch(
    private val context: Context,
    private val scope: CoroutineScope,
    private val message: suspend (String) -> Unit,
) {
    private val mutableState = MutableStateFlow(SemanticState())
    val state = mutableState.asStateFlow()
    private var task: Job? = null
    private var corpus: List<SemanticPassage>? = null
    private val index by lazy {
        SemanticIndex(File(context.noBackupFilesDir, "post-vectors.db"), E5Encoder.MODEL, E5Encoder.DIMENSION)
    }

    fun clear(invalidate: Boolean = false) {
        task?.cancel()
        mutableState.value = SemanticState()
        if (invalidate) corpus = null
    }

    fun submit(query: String, locations: List<ArchiveLocation>, archives: List<PostArchive>, complete: Boolean) {
        clear()
        if (query.isBlank() || locations.isEmpty()) return
        runIndex(query.trim(), complete, load = {
            corpus ?: withContext(Dispatchers.IO) {
                context.postPassages(locations, archives)
            }.also { corpus = it }
        })
    }

    suspend fun related(key: String, passages: List<SemanticPassage>): List<SemanticHit>? =
        withContext(Dispatchers.IO) { inference.withLock { index.related(key, passages) } }

    suspend fun questionPassages(
        question: String,
        locations: List<ArchiveLocation>,
        archives: List<PostArchive>,
    ): List<SemanticHit> = withContext(Dispatchers.IO) {
        val passages = context.postPassages(locations, archives)
        if (passages.isEmpty()) return@withContext emptyList()
        val related = if (E5Encoder.installed(context)) {
            inference.withLock {
                E5Encoder(context).use { encoder ->
                    index.search(question, passages, encoder::encode, complete = false).relatedPassages()
                }
            }
        } else emptyList()
        questionMatches(question, passages, related)
    }

    fun indexPost(passages: List<SemanticPassage>, onIndexed: () -> Unit) {
        clear()
        runIndex(query = null, complete = false, load = { passages }, onIndexed = onIndexed)
    }

    private fun runIndex(
        query: String?,
        complete: Boolean,
        load: suspend () -> List<SemanticPassage>,
        onIndexed: () -> Unit = {},
    ) {
        task = scope.launch {
            var installing = false
            fun progress(label: String) {
                mutableState.update { if (isActive) SemanticState(progress = label) else it }
            }
            try {
                progress("正在整理搜尋內容…")
                val passages = load()
                if (passages.isEmpty()) {
                    mutableState.value = SemanticState()
                    return@launch
                }
                if (!withContext(Dispatchers.IO) { E5Encoder.installed(context) }) {
                    val consent = CompletableDeferred<Unit>()
                    mutableState.value = SemanticState(confirmDownload = { consent.complete(Unit) })
                    consent.await()
                    installing = true
                    progress("正在下載離線搜尋模型…")
                    E5Encoder.install(context) { progress("正在下載離線搜尋模型 ${(it * 100).toInt()}%") }
                    installing = false
                }
                progress(if (query == null) "正在建立離線索引…" else "正在搜尋相關貼文…")
                val hits = withContext(Dispatchers.IO) {
                    inference.withLock {
                        E5Encoder(context).use { encoder ->
                            val report = { done: Int, count: Int -> progress("正在建立離線索引 $done / $count") }
                            if (query != null) index.search(query, passages, encoder::encode, complete, report)
                            else {
                                index.index(passages, encoder::encode, onProgress = report)
                                emptyList()
                            }
                        }
                    }
                }
                mutableState.value = SemanticState(hits = hits)
                onIndexed()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                ensureActive()
                mutableState.value = SemanticState()
                message(when {
                    installing -> "無法下載離線搜尋模型，請確認網路與儲存空間"
                    query == null -> "無法建立這篇貼文的索引"
                    else -> "語意搜尋失敗，仍可搜尋關鍵字"
                })
            }
        }
    }

    private companion object {
        val inference = Mutex()
    }
}

internal val semanticDownloadSize = "${(E5Encoder.DOWNLOAD_BYTES + 999_999) / 1_000_000} MB"

@Composable
internal fun SemanticConsent(state: SemanticState, dismiss: () -> Unit) {
    val confirm = state.confirmDownload ?: return
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text("下載離線搜尋模型？") },
        text = {
            Text("Multilingual E5 Small 約 $semanticDownloadSize。下載後可跨語言搜尋和尋找相似貼文。貼文、文章與搜尋詞只在手機處理，不含個人備註，也不用付 API 費用。")
        },
        confirmButton = { TextButton(onClick = confirm) { Text("下載並搜尋") } },
        dismissButton = { TextButton(onClick = dismiss) { Text("取消") } },
    )
}

internal suspend fun Context.postPassages(
    locations: List<ArchiveLocation>,
    archives: List<PostArchive>,
): List<SemanticPassage> = buildList {
    val managed = archives.associateBy(PostArchive::id)
    for (location in locations) {
        currentCoroutineContext().ensureActive()
        val title: String?
        val body: String
        when (location) {
            is ArchiveLocation.Managed -> {
                val archive = managed.getValue(location.id)
                title = archive.article?.title
                body = archive.text
            }
            is ArchiveLocation.External -> {
                val document = location.document
                val platform = document.sourceUrl?.let(SocialPostPlatform::fromUrl) ?: continue
                if (document.textTruncated) {
                    val full = try {
                        val input = contentResolver.openInputStream(document.markdownUri) ?: continue
                        readPostMarkdown(input, "${document.title}.md", images = null) { null }
                    } catch (_: IOException) {
                        continue
                    } catch (_: SecurityException) {
                        continue
                    }
                    if (full.sourceUrl != document.sourceUrl) continue
                    body = full.text
                    title = full.articleTitle.takeIf { platform == SocialPostPlatform.X }
                } else {
                    body = document.text
                    title = document.articleTitle.takeIf { platform == SocialPostPlatform.X }
                }
            }
        }
        addAll(semanticPassages(location.key, body))
        if (title == null) continue
        addAll(semanticPassages(location.key, title))
        val article = try {
            val input = when (location) {
                is ArchiveLocation.Managed -> appContainer.postArchives.articleMarkdownFile(location.id)?.inputStream()
                is ArchiveLocation.External -> location.document.articleUri?.let { contentResolver.openInputStream(it) }
            } ?: continue
            readPostMarkdown(input, POST_ARTICLE_MARKDOWN_NAME, images = null) { null }
        } catch (_: IOException) {
            continue
        } catch (_: SecurityException) {
            continue
        }
        if (article.title.articleHeading() != title.articleHeading() ||
            article.sourceUrl?.let(SocialPostPlatform::fromUrl) != SocialPostPlatform.X) continue
        for (section in article.sections.filterIsInstance<PostMarkdownSection.Paragraph>()) {
            addAll(semanticPassages(location.key, section.markdown.articleText().unescapePostMarkdown(), article = true))
        }
    }
}
