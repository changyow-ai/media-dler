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
import com.changyow.mediadler.data.post.readPostMarkdown
import com.changyow.mediadler.data.semantic.E5Encoder
import com.changyow.mediadler.data.semantic.SemanticHit
import com.changyow.mediadler.data.semantic.SemanticIndex
import com.changyow.mediadler.data.semantic.SemanticPassage
import com.changyow.mediadler.data.semantic.semanticPassages
import com.changyow.mediadler.data.storage.requireSafChildren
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

    fun clear(invalidate: Boolean = false) {
        task?.cancel()
        mutableState.value = SemanticState()
        if (invalidate) corpus = null
    }

    fun submit(query: String, locations: List<ArchiveLocation>, archives: List<PostArchive>, complete: Boolean) {
        clear()
        if (query.isBlank() || locations.isEmpty()) return
        task = scope.launch {
            var installing = false
            fun progress(label: String) {
                mutableState.update { if (isActive) SemanticState(progress = label) else it }
            }
            try {
                progress("正在整理搜尋內容…")
                val passages = corpus ?: withContext(Dispatchers.IO) {
                    context.postPassages(locations, archives)
                }.also { corpus = it }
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
                    withContext(Dispatchers.IO) {
                        E5Encoder.install(context) { progress("正在下載離線搜尋模型 ${(it * 100).toInt()}%") }
                    }
                    installing = false
                }
                progress("正在搜尋相關貼文…")
                val hits = withContext(Dispatchers.IO) {
                    inference.withLock {
                        val index = SemanticIndex(
                            File(context.noBackupFilesDir, "post-vectors.db"), E5Encoder.MODEL, E5Encoder.DIMENSION,
                        )
                        E5Encoder(context).use { encoder ->
                            index.search(query.trim(), passages, encoder::encode, complete) { done, count ->
                                progress("正在建立離線索引 $done / $count")
                            }
                        }
                    }
                }
                mutableState.value = SemanticState(hits = hits)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                ensureActive()
                mutableState.value = SemanticState()
                message(if (installing) "無法下載離線搜尋模型，請確認網路與儲存空間" else "語意搜尋失敗，仍可搜尋關鍵字")
            }
        }
    }

    private companion object {
        val inference = Mutex()
    }
}

@Composable
internal fun SemanticConsent(search: SemanticSearch, state: SemanticState) {
    val confirm = state.confirmDownload ?: return
    val size = (E5Encoder.DOWNLOAD_BYTES + 999_999) / 1_000_000
    AlertDialog(
        onDismissRequest = { search.clear() },
        title = { Text("下載離線搜尋模型？") },
        text = {
            Text("Multilingual E5 Small 約 $size MB。下載後按搜尋鍵，就能跨語言找回收藏。貼文、文章與搜尋詞只在手機處理，不含個人備註，也不用付 API 費用。")
        },
        confirmButton = { TextButton(onClick = confirm) { Text("下載並搜尋") } },
        dismissButton = { TextButton(onClick = { search.clear() }) { Text("取消") } },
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
            is ArchiveLocation.Library -> {
                val document = location.document
                if (document.sourceUrl?.let(SocialPostPlatform::fromUrl) == null) continue
                title = document.articleTitle
                body = document.text
            }
        }
        addAll(semanticPassages(location.key, body))
        if (title == null) continue
        addAll(semanticPassages(location.key, title))
        val article = try {
            val input = when (location) {
                is ArchiveLocation.Managed -> appContainer.postArchives.articleMarkdownFile(location.id)?.inputStream()
                is ArchiveLocation.Library -> contentResolver.requireSafChildren(location.document.parentUri)
                    .singleOrNull { it.name == POST_ARTICLE_MARKDOWN_NAME && !it.isDirectory }
                    ?.let { contentResolver.openInputStream(it.uri) }
            } ?: continue
            readPostMarkdown(input, POST_ARTICLE_MARKDOWN_NAME, images = null) { null }
        } catch (_: IOException) {
            continue
        } catch (_: SecurityException) {
            continue
        }
        if (article.title != title) continue
        for (section in article.sections.filterIsInstance<PostMarkdownSection.Paragraph>()) {
            addAll(semanticPassages(location.key, section.text))
        }
    }
}
