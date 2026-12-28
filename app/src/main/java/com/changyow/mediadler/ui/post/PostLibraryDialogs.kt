package com.changyow.mediadler.ui.post

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.io.Serializable

internal data class LibraryExport(val key: String? = null) : Serializable

@Composable
internal fun PostLibraryExportDialog(
    request: LibraryExport,
    rows: List<ArchiveListItem>?,
    transfer: PostLibraryTransfer,
    dismiss: () -> Unit,
) {
    val whole = request.key == null
    val post = if (whole) null else rows?.find { it.location.key == request.key }
    val available = if (whole) !rows.isNullOrEmpty() else post != null
    var sharing by rememberSaveable { mutableStateOf(false) }
    var shareNotes by rememberSaveable { mutableStateOf(false) }
    var destination by rememberSaveable { mutableStateOf<Uri?>(null) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) {
        destination = it
    }
    LaunchedEffect(destination, available) {
        val uri = destination ?: return@LaunchedEffect
        if (!available) return@LaunchedEffect
        dismiss()
        transfer.export(uri, includeNotes = !sharing || shareNotes, single = post?.location)
    }
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(if (whole) "匯出整庫 ZIP" else "匯出貼文 ZIP") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                when {
                    rows == null -> Text("正在讀取收藏…")
                    post != null -> Text(
                        post.labels.shortTitle ?: post.articleTitle ?: post.text.ifBlank { post.title },
                        maxLines = 2, overflow = TextOverflow.Ellipsis,
                    )
                    !whole -> Text("找不到選取的貼文。")
                    rows.isEmpty() -> Text("目前沒有可匯出的收藏。")
                    else -> Text("匯出 App 內和外部的全部收藏及附件。清單目前共 ${rows.size} 篇。")
                }
                if (available) {
                    Column(Modifier.selectableGroup()) {
                        TransferChoice("本機備份（含備註）", !sharing) { sharing = false }
                        TransferChoice("分享副本", sharing) { sharing = true }
                    }
                    if (sharing) {
                        Row(
                            Modifier.fillMaxWidth().toggleable(shareNotes, role = Role.Checkbox, onValueChange = { shareNotes = it })
                                .padding(start = 32.dp, top = 12.dp, bottom = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Checkbox(shareNotes, onCheckedChange = null)
                            Text("包含個人備註")
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = available,
                onClick = { picker.launch(if (whole) "貼文收藏.zip" else "貼文備份.zip") },
            ) { Text("選擇儲存位置") }
        },
        dismissButton = { TextButton(onClick = dismiss) { Text("取消") } },
    )
}

@Composable
internal fun PostLibraryTransferDialog(transfer: PostLibraryTransfer, state: LibraryTransferState) {
    when (state) {
        LibraryTransferState.Idle -> Unit
        is LibraryTransferState.Busy -> AlertDialog(
            onDismissRequest = transfer::cancel,
            title = { Text(state.message) },
            text = { LinearProgressIndicator(Modifier.fillMaxWidth()) },
            confirmButton = { TextButton(onClick = transfer::cancel) { Text("取消") } },
        )
        is LibraryTransferState.Choose -> {
            var selection by rememberSaveable { mutableStateOf<Int?>(null) }
            AlertDialog(
                onDismissRequest = transfer::cancel,
                title = { Text("還原貼文") },
                text = {
                    LazyColumn(Modifier.selectableGroup()) {
                        if (state.unreadable.isNotEmpty()) item {
                            Text("有 ${state.unreadable.size} 項無法讀取", color = MaterialTheme.colorScheme.error)
                        }
                        item { TransferChoice("全部還原", selection == null) { selection = null } }
                        itemsIndexed(state.choices) { index, title ->
                            TransferChoice(title, selection == index) { selection = index }
                        }
                        items(state.unreadable) {
                            Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(vertical = 4.dp))
                        }
                    }
                },
                confirmButton = {
                    TextButton(enabled = state.choices.isNotEmpty(), onClick = { transfer.restore(selection) }) { Text("還原") }
                },
                dismissButton = { TextButton(onClick = transfer::cancel) { Text("取消") } },
            )
        }
        is LibraryTransferState.Conflict -> AlertDialog(
            onDismissRequest = transfer::cancel,
            title = { Text("要另存一份嗎？") },
            text = {
                Text("「${state.title}」與現有收藏的內容或版本不同。另存會保留兩份貼文。", Modifier.verticalScroll(rememberScrollState()))
            },
            confirmButton = { TextButton(onClick = { transfer.resolve(true) }) { Text("另存") } },
            dismissButton = { TextButton(onClick = { transfer.resolve(false) }) { Text("略過") } },
        )
        is LibraryTransferState.Summary -> AlertDialog(
            onDismissRequest = transfer::cancel,
            title = { Text(state.message) },
            text = {
                LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(state.errors) { Text(it, color = MaterialTheme.colorScheme.error) }
                }
            },
            confirmButton = { TextButton(onClick = transfer::cancel) { Text("完成") } },
        )
    }
}

@Composable
private fun TransferChoice(label: String, selected: Boolean, choose: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().selectable(selected, role = Role.RadioButton, onClick = choose).padding(vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        RadioButton(selected, onClick = null)
        Text(label)
    }
}
