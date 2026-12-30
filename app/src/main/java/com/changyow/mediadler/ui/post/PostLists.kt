package com.changyow.mediadler.ui.post

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.changyow.mediadler.PostMarkdownActivity
import com.changyow.mediadler.ShareReceiverActivity
import com.changyow.mediadler.core.model.ApiProfile
import com.changyow.mediadler.core.model.PostAiConfig
import com.changyow.mediadler.data.api.ApiClient
import com.changyow.mediadler.data.post.PostLink
import com.changyow.mediadler.data.post.PostTrackingStore
import com.changyow.mediadler.data.post.postSourceKey
import java.io.IOException
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.launch

internal enum class PostList(val label: String) { SAVED("已儲存"), TODAY("今日分享"), LATER("暫存") }

internal fun ArchiveLocation.intent(context: Context): Intent = when (this) {
    is ArchiveLocation.Managed -> PostMarkdownActivity.intent(context, id)
    is ArchiveLocation.Published -> PostMarkdownActivity.publishedIntent(context, id)
    is ArchiveLocation.Library -> PostMarkdownActivity.documentIntent(context, treeUri, document.parentUri, document.markdownUri)
}

@Composable
internal fun PostListPicker(selected: PostList, onSelect: (PostList) -> Unit) {
    TabRow(
        selectedTabIndex = selected.ordinal,
        modifier = Modifier.widthIn(max = 760.dp).fillMaxWidth().padding(horizontal = 12.dp),
        containerColor = MaterialTheme.colorScheme.background,
    ) {
        PostList.entries.forEach { list ->
            Tab(
                selected = list == selected,
                onClick = { onSelect(list) },
                modifier = Modifier.heightIn(min = 48.dp),
                selectedContentColor = MaterialTheme.colorScheme.primary,
                unselectedContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
            ) { Text(list.label, style = MaterialTheme.typography.labelLarge) }
        }
    }
}

@Composable
internal fun TrackedPostList(
    list: PostList,
    tracking: PostTrackingStore,
    archives: List<Pair<String, ArchiveLocation>>,
    generateText: suspend (ApiProfile, PostAiConfig, String, String) -> String = ApiClient::generateText,
) {
    val records by tracking.posts.collectAsStateWithLifecycle(initialValue = null, minActiveState = Lifecycle.State.RESUMED)
    val state = records ?: return
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val today = remember(state.today) { state.today.entries.sortedByDescending { it.value.sharedAt } }
    val readable = remember(today) { today.map { it.value }.filter { it.excerpt.isNotBlank() } }
    var digest by remember(list, state.today) { mutableStateOf(false) }
    if (digest) DailyDigestDialog(tracking, state.today, readable, generateText) { digest = false }
    val backups = remember(archives) {
        buildMap<String, ArchiveLocation> {
            archives.forEach { (url, location) -> putIfAbsent(postSourceKey(url), location) }
        }
    }
    key(list) {
        LazyColumn(
            modifier = Modifier.widthIn(max = 760.dp).fillMaxSize(),
            contentPadding = PaddingValues(start = 16.dp, top = 12.dp, end = 16.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (list == PostList.TODAY) {
                val enabled = state.enabledSince != null
                item {
                    Row(
                        Modifier.fillMaxWidth().toggleable(enabled, role = Role.Switch) { value ->
                            scope.launch {
                                try {
                                    tracking.setEnabled(value)
                                } catch (_: IOException) {
                                    Toast.makeText(context, "無法變更今日分享設定", Toast.LENGTH_SHORT).show()
                                }
                            }
                        },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("記錄今日分享", modifier = Modifier.weight(1f))
                        Switch(checked = enabled, onCheckedChange = null)
                    }
                    Text(
                        "在手機保留當天的連結和文字節錄，換日或關閉時清除。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (enabled) item {
                    when {
                        today.isEmpty() -> Text("今天還沒有分享貼文")
                        readable.isEmpty() -> Text("今天的分享沒有可整理的文字")
                        else -> Button(onClick = { digest = true }) { Text("今日摘要") }
                    }
                }
                val time = DateFormat.getTimeInstance(DateFormat.SHORT)
                items(today, key = { it.key }) { (id, share) ->
                    TrackedPostListItem(share.link, time.format(Date(share.sharedAt)), backups[id])
                }
            } else {
                if (state.later.isEmpty()) item { Text("目前沒有暫存的貼文") }
                val time = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT)
                items(state.later.entries.sortedBy { it.value.expiresAt }, key = { it.key }) { (id, temporary) ->
                    TrackedPostListItem(temporary.link, "${time.format(Date(temporary.expiresAt))} 到期", backups[id])
                }
            }
        }
    }
}

@Composable
private fun TrackedPostListItem(post: PostLink, time: String, backup: ArchiveLocation?) {
    val context = LocalContext.current
    TrackedPostRow(post, time) {
        if (backup != null) {
            TextButton(onClick = { context.startActivity(backup.intent(context)) }) { Text("開啟備份") }
        } else {
            TextButton(onClick = { context.startActivity(ShareReceiverActivity.forLink(context, post.sourceUrl)) }) {
                Text("儲存貼文")
            }
        }
    }
}

@Composable
internal fun TrackedPostRow(post: PostLink, time: String? = null, action: @Composable () -> Unit = {}) {
    val context = LocalContext.current
    Card {
        Row(
            Modifier.fillMaxWidth().clickable(onClickLabel = "開啟原文") {
                try {
                    context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(post.sourceUrl)))
                } catch (_: ActivityNotFoundException) {
                    Toast.makeText(context, "無法開啟原始網頁", Toast.LENGTH_SHORT).show()
                }
            }.padding(start = 16.dp, end = 12.dp, top = 12.dp, bottom = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(post.title, style = MaterialTheme.typography.titleMedium, maxLines = 3, overflow = TextOverflow.Ellipsis)
                Text(listOfNotNull(post.platform, time).joinToString(" · "), style = MaterialTheme.typography.bodySmall)
            }
            action()
            Icon(Icons.AutoMirrored.Outlined.OpenInNew, contentDescription = "開啟原文", tint = MaterialTheme.colorScheme.primary)
        }
    }
}
