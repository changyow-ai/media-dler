package com.changyow.mediadler.ui.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.changyow.mediadler.core.model.ApiProfile
import com.changyow.mediadler.core.model.ApiProvider
import com.changyow.mediadler.core.model.AppSettings
import com.changyow.mediadler.data.api.ApiClient
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.launch

private val postModels = mapOf(
    "gpt-6.1-terra" to "GPT-6.1 Terra",
    "gpt-6-luna" to "GPT-6 Luna",
    "gpt-6.2-sol" to "GPT-6.2 Sol",
    "gpt-6.3-astra" to "GPT-6.3 Astra",
)

private val efforts = mapOf("low" to "低", "medium" to "中", "high" to "高")
private val routerModels = listOf("openai/whisper-large-v3-turbo", "openai/whisper-large-v3", "openai/whisper-1")

@Composable
internal fun ApiSettings(settings: AppSettings, update: ((AppSettings) -> AppSettings) -> Unit) {
    var editing by remember { mutableStateOf<ApiProfile?>(null) }
    SettingSection("API 金鑰") {
        settings.apiProfiles.forEachIndexed { index, profile ->
            key(profile.id) {
                if (index > 0) HorizontalDivider()
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 56.dp)
                        .clickable(role = Role.Button, onClickLabel = "編輯") { editing = profile },
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(profile.name, style = MaterialTheme.typography.titleSmall)
                        Text(
                            "${profile.provider.label}  ·  ${profile.maskedKey}",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        val usage = settings.usage(profile.id)
                        if (!profile.isReady || usage.isNotEmpty()) {
                            Text(
                                if (profile.isReady) usage else "請補齊 API 設定",
                                color = if (profile.isReady) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                                style = MaterialTheme.typography.labelMedium,
                            )
                        }
                    }
                    Icon(Icons.Outlined.Edit, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                }
            }
        }
        Button(
            onClick = {
                val provider = ApiProvider.OPENAI
                editing = ApiProfile(UUID.randomUUID().toString(), "", provider, provider.defaultBaseUrl, "")
            },
            modifier = Modifier.fillMaxWidth(),
        ) {
            Icon(Icons.Default.Add, null, Modifier.size(20.dp))
            Text("新增 API", Modifier.padding(start = 6.dp))
        }
    }

    val openAi = settings.apiProfiles.filter { it.provider == ApiProvider.OPENAI && it.isReady }
    if (openAi.isNotEmpty()) SettingSection("貼文整理") {
        ProfilePicker(openAi, settings.postAi.profileId, "停用") { id ->
            update { it.copy(postAi = it.postAi.copy(profileId = id)) }
        }
        if (settings.postProfile != null) {
            DropdownSetting("模型", postModels.keys.toList(), settings.postAi.model, postModels::getValue) { model ->
                update { it.copy(postAi = it.postAi.copy(model = model)) }
            }
            Text("推理程度", style = MaterialTheme.typography.bodyMedium)
            ChoiceChips(efforts.keys.toList(), settings.postAi.effort, efforts::getValue) { effort ->
                update { it.copy(postAi = it.postAi.copy(effort = effort)) }
            }
        }
    }

    editing?.let { draft ->
        ApiEditor(
            original = draft,
            settings = settings,
            close = { editing = null },
            save = { profile ->
                update { current ->
                    val profiles = current.apiProfiles.toMutableList()
                    val index = profiles.indexOfFirst { it.id == profile.id }
                    if (index < 0) profiles.add(profile) else profiles[index] = profile
                    current.copy(apiProfiles = profiles)
                }
                editing = null
            },
            delete = {
                update { it.removeApiProfile(draft.id) }
                editing = null
            },
        )
    }
}

private fun AppSettings.usage(id: String) = buildList {
    if (cloud.profileId == id) add("雲端轉錄")
    if (postAi.profileId == id) add("貼文整理")
}.joinToString("、")

@Composable
private fun ApiEditor(
    original: ApiProfile,
    settings: AppSettings,
    close: () -> Unit,
    save: (ApiProfile) -> Unit,
    delete: () -> Unit,
) {
    val isNew = settings.apiProfiles.none { it.id == original.id }
    var draft by remember { mutableStateOf(original.copy(apiKey = "")) }
    val url = draft.baseUrl.trim().trimEnd('/')
    val keepKey = !isNew && url == original.baseUrl && original.apiKey.isNotEmpty()
    val candidate = draft.copy(
        name = draft.name.trim(),
        baseUrl = url,
        apiKey = if (keepKey && draft.apiKey.isEmpty()) original.apiKey else draft.apiKey.trim(),
    )
    val duplicate = settings.apiProfiles.any { it.id != draft.id && it.name.equals(candidate.name, ignoreCase = true) }
    val scope = rememberCoroutineScope()
    var testing by remember { mutableStateOf(false) }
    var tested by remember(candidate) { mutableStateOf(false) }
    var failure by remember(candidate) { mutableStateOf<String?>(null) }
    var removing by remember { mutableStateOf(false) }

    if (removing) {
        val usage = settings.usage(original.id)
        AlertDialog(
            onDismissRequest = { removing = false },
            title = { Text("刪除「${original.name}」？") },
            text = {
                val impact = if (usage.isEmpty()) "將移除手機上的這組金鑰。" else "將解除「$usage」的 API 設定。"
                Text(if (settings.cloud.profileId == original.id) impact + "進行中的轉錄仍會使用原金鑰。" else impact)
            },
            confirmButton = { TextButton(onClick = delete) { Text("刪除", color = MaterialTheme.colorScheme.error) } },
            dismissButton = { TextButton(onClick = { removing = false }) { Text("取消") } },
        )
        return
    }
    AlertDialog(
        onDismissRequest = close,
        title = { Text(if (isNew) "新增 API" else "編輯 API") },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (isNew) {
                    ChoiceChips(ApiProvider.entries, draft.provider, { it.label }) { provider ->
                        if (!testing && provider != draft.provider) {
                            draft = draft.copy(provider = provider, baseUrl = provider.defaultBaseUrl, apiKey = "")
                        }
                    }
                } else {
                    Text(original.provider.label, style = MaterialTheme.typography.titleSmall)
                }
                OutlinedTextField(
                    value = draft.name, onValueChange = { draft = draft.copy(name = it) },
                    modifier = Modifier.fillMaxWidth(), singleLine = true, enabled = !testing,
                    label = { Text("名稱") }, isError = duplicate,
                )
                if (duplicate) Text("這個名稱已使用", color = MaterialTheme.colorScheme.error)
                OutlinedTextField(
                    value = draft.baseUrl,
                    onValueChange = { address ->
                        val sameAddress = address.trim().trimEnd('/') == url
                        draft = draft.copy(baseUrl = address, apiKey = if (sameAddress) draft.apiKey else "")
                    },
                    modifier = Modifier.fillMaxWidth(), singleLine = true, enabled = !testing,
                    label = { Text("API 位址") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    isError = !candidate.validUrl,
                )
                if (!candidate.validUrl) Text("請輸入有效的 HTTPS 位址", color = MaterialTheme.colorScheme.error)
                OutlinedTextField(
                    value = draft.apiKey, onValueChange = { draft = draft.copy(apiKey = it.trim()) },
                    modifier = Modifier.fillMaxWidth(), singleLine = true, enabled = !testing,
                    label = { Text(if (keepKey) "更換金鑰（選填）" else "API 金鑰") },
                    placeholder = { if (keepKey) Text(original.maskedKey) },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    visualTransformation = PasswordVisualTransformation(),
                    isError = candidate.apiKey.isNotEmpty() && !candidate.validKey,
                )
                if (candidate.apiKey.isNotEmpty() && !candidate.validKey) {
                    Text("金鑰只能包含半形英數字與符號", color = MaterialTheme.colorScheme.error)
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    TextButton(
                        enabled = !testing && candidate.validUrl && candidate.validKey,
                        onClick = {
                            testing = true
                            failure = null
                            tested = false
                            scope.launch {
                                try {
                                    ApiClient.testConnection(candidate)
                                    tested = true
                                } catch (e: IOException) {
                                    failure = e.message
                                } finally {
                                    testing = false
                                }
                            }
                        },
                    ) {
                        if (testing) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                        Text(if (testing) " 測試中" else "測試連線")
                    }
                    if (!isNew) TextButton(enabled = !testing, onClick = { removing = true }) {
                        Text("刪除", color = MaterialTheme.colorScheme.error)
                    }
                }
                if (tested) Text("連線成功", color = MaterialTheme.colorScheme.primary)
                failure?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            TextButton(enabled = !testing && candidate.isReady && !duplicate, onClick = { save(candidate) }) { Text("儲存") }
        },
        dismissButton = { TextButton(onClick = close) { Text("取消") } },
    )
}

@Composable
private fun ProfilePicker(profiles: List<ApiProfile>, selectedId: String?, none: String, select: (String?) -> Unit) {
    DropdownSetting(
        label = "API",
        options = listOf(null) + profiles,
        selected = profiles.find { it.id == selectedId },
        optionLabel = { it?.name ?: none },
        onSelect = { select(it?.id) },
    )
}

@Composable
internal fun CloudApiSettings(settings: AppSettings, update: ((AppSettings) -> AppSettings) -> Unit, manage: () -> Unit) {
    val available = settings.apiProfiles.filter(ApiProfile::isReady)
    if (available.isNotEmpty()) {
        ProfilePicker(available, settings.cloud.profileId, "未選擇") { id ->
            update { current ->
                val model = current.cloud.openRouterModel.ifBlank { routerModels.first() }
                current.copy(cloud = current.cloud.copy(profileId = id, openRouterModel = model))
            }
        }
    }
    val profile = available.find { it.id == settings.cloud.profileId }
    if (profile?.provider == ApiProvider.OPENROUTER) {
        var custom by remember { mutableStateOf<String?>(null) }
        val model = settings.cloud.openRouterModel
        DropdownSetting(
            "轉錄模型", (routerModels + model).filter(String::isNotBlank).distinct() + "",
            model, { it.ifEmpty { "自訂模型…" } },
        ) { chosen ->
            if (chosen.isEmpty()) custom = model
            else update { it.copy(cloud = it.cloud.copy(openRouterModel = chosen)) }
        }
        custom?.let { value ->
            AlertDialog(
                onDismissRequest = { custom = null },
                title = { Text("自訂轉錄模型") },
                text = {
                    OutlinedTextField(
                        value = value, onValueChange = { custom = it }, singleLine = true,
                        label = { Text("模型名稱") },
                    )
                },
                confirmButton = {
                    TextButton(enabled = value.isNotBlank(), onClick = {
                        update { it.copy(cloud = it.cloud.copy(openRouterModel = value.trim())) }
                        custom = null
                    }) { Text("儲存") }
                },
                dismissButton = { TextButton(onClick = { custom = null }) { Text("取消") } },
            )
        }
    } else if (profile != null) {
        Text("轉錄模型  ·  ${settings.transcriptionModel}", style = MaterialTheme.typography.bodyMedium)
    }
    TextButton(onClick = manage) { Text(if (available.isEmpty()) "新增 API" else "管理 API") }
}
