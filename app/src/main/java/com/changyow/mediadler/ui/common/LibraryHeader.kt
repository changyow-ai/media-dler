package com.changyow.mediadler.ui.common

import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.getSystemService
import com.changyow.mediadler.ShareReceiverActivity
import com.changyow.mediadler.core.extract.UrlExtractor

@Composable
internal fun LibraryHeader(title: String, options: List<Pair<String, () -> Unit>>) {
    val context = LocalContext.current
    ScreenHeader(title) {
        Button(onClick = { pasteUrlAndDownload(context) }, contentPadding = PaddingValues(horizontal = 16.dp)) {
            Icon(Icons.Filled.ContentPaste, contentDescription = null, modifier = Modifier.size(18.dp))
            Text("貼上連結", modifier = Modifier.padding(start = 8.dp))
        }
        if (options.isNotEmpty()) LibraryMenu("${title}選項", options)
    }
}

internal enum class LibrarySelection(
    val unit: String,
    val closeDescription: String,
    val deleteDescription: String,
    val deleteIcon: ImageVector,
) {
    DOWNLOADS("項", "結束選取下載", "刪除所選下載與檔案", Icons.Filled.DeleteOutline),
    POSTS("則", "離開選取", "刪除所選貼文", Icons.Outlined.DeleteOutline),
}

@Composable
internal fun LibrarySelectionHeader(
    library: LibrarySelection,
    selected: Collection<String>,
    selectable: Collection<String>,
    onSelectionChange: (ArrayList<String>) -> Unit,
    onClose: () -> Unit,
    onDelete: () -> Unit,
    enabled: Boolean = true,
    deleteEnabled: Boolean = true,
) {
    val allSelected = selectable.isNotEmpty() && selected.containsAll(selectable)
    Row(
        Modifier.widthIn(max = 760.dp).fillMaxWidth().statusBarsPadding().padding(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = onClose, enabled = enabled) {
            Icon(Icons.Filled.Close, contentDescription = library.closeDescription)
        }
        Text(
            "已選取 ${selected.size} ${library.unit}",
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.titleMedium,
        )
        TextButton(
            onClick = { onSelectionChange(if (allSelected) arrayListOf() else ArrayList(selectable)) },
            enabled = enabled && selectable.isNotEmpty(),
        ) { Text(if (allSelected) "取消全選" else "全選") }
        IconButton(onClick = onDelete, enabled = enabled && deleteEnabled && selected.isNotEmpty()) {
            Icon(
                library.deleteIcon, contentDescription = library.deleteDescription,
                tint = if (selected.isNotEmpty()) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
internal fun LibraryMenu(description: String, options: List<Pair<String, () -> Unit>>) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { expanded = true }) {
            Icon(Icons.Filled.MoreVert, contentDescription = description)
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            options.forEach { (label, action) ->
                DropdownMenuItem(
                    text = { Text(label) },
                    onClick = {
                        expanded = false
                        action()
                    },
                )
            }
        }
    }
}

private fun pasteUrlAndDownload(context: Context) {
    val clip = context.getSystemService<ClipboardManager>()?.primaryClip
    val text = clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(context)?.toString()
    val url = UrlExtractor.firstUrl(text)
    if (url == null) {
        Toast.makeText(context, "剪貼簿沒有可用的連結", Toast.LENGTH_SHORT).show()
        return
    }
    context.startActivity(ShareReceiverActivity.forLink(context, url))
}
