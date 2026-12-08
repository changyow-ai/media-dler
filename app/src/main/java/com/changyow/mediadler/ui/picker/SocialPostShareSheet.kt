package com.changyow.mediadler.ui.picker

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.changyow.mediadler.download.PostBackupWorker
import com.changyow.mediadler.ui.common.RequestNotificationPermission
import kotlinx.coroutines.launch

@Composable
internal fun SocialPostShareSheet(
    platform: String,
    onBackup: suspend (String?) -> String?,
    onDownload: () -> Unit,
    onTranscribe: () -> Unit,
    onClose: () -> Unit,
) {
    var note by rememberSaveable { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    RequestNotificationPermission()
    PickerDialog(onClose = { if (!busy) onClose() }) {
        Column(
            modifier = Modifier.verticalScroll(rememberScrollState()).padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            PickerHeader("$platform 貼文", onClose = { if (!busy) onClose() })
            OutlinedTextField(
                value = note,
                onValueChange = { if (it.length <= PostBackupWorker.NOTE_LIMIT) note = it },
                label = { Text("備註（選填）") },
                maxLines = 4,
                enabled = !busy,
                modifier = Modifier.fillMaxWidth(),
            )
            Button(
                onClick = {
                    busy = true
                    error = null
                    scope.launch {
                        error = onBackup(note.takeIf(String::isNotBlank))
                        busy = false
                    }
                },
                enabled = !busy,
                modifier = Modifier.fillMaxWidth(),
            ) { Text("備份為 Markdown") }
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            OutlinedButton(onClick = onDownload, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                Text("下載媒體")
            }
            OutlinedButton(onClick = onTranscribe, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                Text("轉文字")
            }
        }
    }
}
