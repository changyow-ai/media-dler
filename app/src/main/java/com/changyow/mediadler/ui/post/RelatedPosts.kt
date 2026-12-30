package com.changyow.mediadler.ui.post

import android.content.Context
import androidx.compose.foundation.clickable
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.outlined.ManageSearch
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.changyow.mediadler.PostMarkdownActivity
import com.changyow.mediadler.appContainer
import com.changyow.mediadler.data.post.PostArchiveLibrary
import com.changyow.mediadler.data.post.PostMediaHit
import com.changyow.mediadler.data.post.postSourceKey
import com.changyow.mediadler.data.semantic.E5Encoder
import com.changyow.mediadler.data.semantic.SemanticHit
import com.changyow.mediadler.data.semantic.SemanticPassage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal const val SEMANTIC_PASSAGE = "相關段落"

internal fun SemanticHit.passageHit() = PostMediaHit(-1, article, SEMANTIC_PASSAGE, text, null, listOf(text))

private data class RelatedPost(val location: ArchiveLocation, val source: String, val title: String)

private sealed interface RelatedPosts {
    data class Message(val text: String) : RelatedPosts
    data class Missing(val passages: List<SemanticPassage>, val needsDownload: Boolean) : RelatedPosts
    data class Matches(val posts: List<Pair<RelatedPost, PostMediaHit>>) : RelatedPosts
}

private suspend fun Context.relatedPosts(
    search: SemanticSearch,
    current: (ArchiveLocation) -> Boolean,
): RelatedPosts = withContext(Dispatchers.IO) {
    val managed = appContainer.postArchives.list()
    val library = PostArchiveLibrary(this@relatedPosts)
    val posts = buildList {
        for (archive in managed) {
            add(RelatedPost(ArchiveLocation.Managed(archive.id), postSourceKey(archive.sourceUrl),
                archive.article?.title ?: archive.author ?: archive.sourceUrl))
        }
        val scanned = library.selectedFolder()?.let { library.scan(it) }
        for (location in externalLocations(appContainer.postArchivePublisher.locations(), scanned)) {
            val document = location.document
            val url = document.sourceUrl ?: continue
            add(RelatedPost(location, postSourceKey(url), document.articleTitle ?: document.author ?: document.title))
        }
    }
    val source = posts.firstOrNull { current(it.location) }
        ?: return@withContext RelatedPosts.Message("找不到這篇收藏")
    val byKey = posts.associateBy { it.location.key }
    val passages = postPassages(posts.map { it.location }, managed)
    val selected = passages.filter { it.key == source.location.key }
    if (selected.isEmpty()) return@withContext RelatedPosts.Message("這篇貼文沒有可比對的文字")
    val hits = search.related(source.location.key, passages)
        ?: return@withContext RelatedPosts.Missing(selected, !E5Encoder.installed(this@relatedPosts))
    val matches = hits.filterNot { byKey.getValue(it.key).source == source.source }
        .distinctBy { byKey.getValue(it.key).source }
        .relatedPassages()
        .map { byKey.getValue(it.key) to it.passageHit() }
    if (matches.isEmpty()) RelatedPosts.Message("已建立索引的收藏中沒有相似貼文")
    else RelatedPosts.Matches(matches)
}

@Composable
internal fun RelatedPostsButton(current: (ArchiveLocation) -> Boolean) {
    var open by rememberSaveable { mutableStateOf(false) }
    IconButton(onClick = { open = true }) {
        Icon(Icons.Outlined.ManageSearch, contentDescription = "相似貼文")
    }
    if (!open) return
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var result by remember { mutableStateOf<RelatedPosts?>(null) }
    val search = remember { SemanticSearch(context.applicationContext, scope) { result = RelatedPosts.Message(it) } }
    val state by search.state.collectAsStateWithLifecycle()
    var generation by remember { mutableIntStateOf(0) }
    LaunchedEffect(generation) {
        result = try {
            context.relatedPosts(search, current)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            RelatedPosts.Message("無法讀取收藏，請稍後再試")
        }
    }
    if (state.confirmDownload != null) {
        SemanticConsent(state) {
            search.clear()
            open = false
        }
        return
    }
    val response = result
    AlertDialog(
        onDismissRequest = { open = false },
        title = { Text("相似貼文") },
        text = {
            when (response) {
                null -> Text("正在比對收藏…")
                is RelatedPosts.Message -> Text(response.text)
                is RelatedPosts.Missing -> Text(state.progress ?: if (response.needsDownload) {
                    "需先下載離線搜尋模型（約 $semanticDownloadSize）"
                } else "這篇貼文還沒有離線索引")
                is RelatedPosts.Matches -> LazyColumn {
                    items(response.posts, key = { it.first.location.key }) { (post, passage) ->
                        ListItem(
                            headlineContent = { Text(post.title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                            supportingContent = { Text(passage.snippet, maxLines = 3, overflow = TextOverflow.Ellipsis) },
                            trailingContent = { Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null) },
                            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                            modifier = Modifier.clickable {
                                open = false
                                context.startActivity(PostMarkdownActivity.atMatch(post.location.intent(context), passage, emptyList()))
                            },
                        )
                    }
                }
            }
        },
        confirmButton = {
            if (response is RelatedPosts.Missing && !state.loading) {
                TextButton(onClick = {
                    search.indexPost(response.passages) {
                        result = null
                        generation++
                    }
                }) { Text("建立索引") }
            }
        },
        dismissButton = { TextButton(onClick = { open = false }) { Text("關閉") } },
    )
}
