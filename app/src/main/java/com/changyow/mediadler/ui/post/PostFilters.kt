package com.changyow.mediadler.ui.post

import android.app.DatePickerDialog
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.outlined.DateRange
import androidx.compose.material.icons.outlined.FilterList
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.InputChip
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.unit.dp
import com.changyow.mediadler.data.post.SocialPostPlatform
import java.io.Serializable
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

internal data class PostFilters(
    val platform: String? = null,
    val author: String = "",
    val start: LocalDate? = null,
    val end: LocalDate? = null,
    val video: Boolean? = null,
    val tag: String? = null,
) : Serializable {
    fun includes(item: ArchiveListItem): Boolean {
        if (tag != null && tag !in item.labels.tags) return false
        if (platform != null && platform != item.platform) return false
        if (author.isNotEmpty() && item.author?.contains(author, ignoreCase = true) != true) return false
        if (video != null && video != item.hasVideo) return false
        if (start == null && end == null) return true
        if (item.createdAt <= 0) return false
        val date = Instant.ofEpochMilli(item.createdAt).atZone(ZoneId.systemDefault()).toLocalDate()
        return (start == null || date >= start) && (end == null || date <= end)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun PostFilterButton(filters: PostFilters, apply: (PostFilters) -> Unit) {
    var open by rememberSaveable { mutableStateOf(false) }
    val focus = LocalFocusManager.current
    IconButton(onClick = { focus.clearFocus(); open = true }) {
        Icon(Icons.Outlined.FilterList, contentDescription = "篩選收藏")
    }
    if (!open) return
    var draft by rememberSaveable { mutableStateOf(filters) }
    AlertDialog(
        onDismissRequest = { open = false },
        title = { Text("篩選收藏") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (option in SocialPostPlatform.entries) {
                        val selected = draft.platform == option.label
                        FilterChip(selected, { draft = draft.copy(platform = if (selected) null else option.label) },
                            label = { Text(option.label) })
                    }
                }
                OutlinedTextField(
                    value = draft.author,
                    onValueChange = { draft = draft.copy(author = it) },
                    label = { Text("作者") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterDate("開始日期", draft.start, maximum = draft.end) { draft = draft.copy(start = it) }
                    FilterDate("結束日期", draft.end, minimum = draft.start) { draft = draft.copy(end = it) }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (option in listOf(true, false)) {
                        val selected = draft.video == option
                        FilterChip(selected, { draft = draft.copy(video = if (selected) null else option) },
                            label = { Text(if (option) "有影片" else "無影片") })
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                apply(draft.copy(author = draft.author.trim()))
                open = false
            }) { Text("套用") }
        },
        dismissButton = {
            TextButton(onClick = { draft = PostFilters() }) { Text("重設") }
            TextButton(onClick = { open = false }) { Text("取消") }
        },
    )
}

@Composable
private fun FilterDate(
    label: String,
    value: LocalDate?,
    minimum: LocalDate? = null,
    maximum: LocalDate? = null,
    select: (LocalDate) -> Unit,
) {
    val context = LocalContext.current
    TextButton(onClick = {
        val date = value ?: LocalDate.now().coerceIn(minimum, maximum)
        val zone = ZoneId.systemDefault()
        val picker = DatePickerDialog(
            context, { _, year, month, day -> select(LocalDate.of(year, month + 1, day)) },
            date.year, date.monthValue - 1, date.dayOfMonth,
        )
        minimum?.let { picker.datePicker.minDate = it.atStartOfDay(zone).toInstant().toEpochMilli() }
        maximum?.let { picker.datePicker.maxDate = it.atStartOfDay(zone).toInstant().toEpochMilli() }
        picker.show()
    }) {
        Icon(Icons.Outlined.DateRange, contentDescription = null, modifier = Modifier.size(18.dp))
        Text(value?.toString() ?: label, Modifier.padding(start = 4.dp))
    }
}

@Composable
internal fun ActivePostFilters(filters: PostFilters, apply: (PostFilters) -> Unit) {
    if (filters == PostFilters()) return
    Row(
        Modifier.widthIn(max = 760.dp).fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        @Composable
        fun chip(label: String, cleared: PostFilters) {
            InputChip(
                selected = true, onClick = { apply(cleared) }, label = { Text(label) },
                trailingIcon = { Icon(Icons.Filled.Close, "清除$label", Modifier.size(18.dp)) },
            )
        }
        filters.tag?.let { chip("#$it", filters.copy(tag = null)) }
        filters.platform?.let { chip(it, filters.copy(platform = null)) }
        if (filters.author.isNotEmpty()) chip(filters.author, filters.copy(author = ""))
        filters.start?.let { chip("$it 起", filters.copy(start = null)) }
        filters.end?.let { chip("$it 止", filters.copy(end = null)) }
        filters.video?.let { chip(if (it) "有影片" else "無影片", filters.copy(video = null)) }
    }
}
