package com.changyow.mediadler.ui.picker

import android.content.ActivityNotFoundException
import android.provider.DocumentsContract
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.changyow.mediadler.core.model.ApiProfile
import com.changyow.mediadler.core.model.PostAiConfig
import com.changyow.mediadler.data.post.PostMarkdownDocument
import com.changyow.mediadler.data.post.SocialPost
import com.changyow.mediadler.data.post.SocialPostPlatform
import com.changyow.mediadler.sharePostFile
import java.io.File
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun SavedThreadImageDialog(
    document: PostMarkdownDocument,
    article: Result<PostMarkdownDocument>?,
    onClose: () -> Unit,
) {
    val platform = remember(document.sourceUrl) {
        document.sourceUrl?.let(SocialPostPlatform::fromUrl)?.label ?: "貼文備份"
    }
    val content by produceState<ThreadImageContent?>(null, document, article) {
        if (document.articleTitle == null || article != null) {
            value = withContext(Dispatchers.Default) { ThreadImageContent(document, article?.getOrNull()) }
        }
    }
    ThreadImagePreview(platform, content, null, onClose)
}

@Composable
internal fun ThreadImageDialog(
    platform: String,
    post: SocialPost?,
    excluded: IntArray,
    profile: ApiProfile?,
    config: PostAiConfig,
    generate: suspend (ApiProfile, PostAiConfig, String, String) -> String,
    onClose: () -> Unit,
) {
    if (post == null || post.entries.size < 2) return
    val content by produceState<ThreadImageContent?>(null, post, excluded) {
        value = withContext(Dispatchers.Default) { ThreadImageContent(post, excluded) }
    }
    ThreadImagePreview(platform, content, ThreadTranslation(profile, config, generate), onClose)
}

private class ThreadTranslation(
    val profile: ApiProfile?,
    val config: PostAiConfig,
    val generate: suspend (ApiProfile, PostAiConfig, String, String) -> String,
)

@Composable
private fun ThreadImagePreview(
    platform: String,
    content: ThreadImageContent?,
    translation: ThreadTranslation?,
    onClose: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var saving by remember { mutableStateOf(false) }
    var pending by rememberSaveable { mutableStateOf<File?>(null) }
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("image/png")) { uri ->
        val source = pending
        pending = null
        if (uri == null) return@rememberLauncherForActivityResult
        checkNotNull(source)
        scope.launch {
            saving = true
            var complete = false
            val message = try {
                withContext(Dispatchers.IO) {
                    val output = context.contentResolver.openOutputStream(uri) ?: throw IOException()
                    output.use { target -> source.inputStream().use { it.copyTo(target) } }
                    complete = true
                }
                "已儲存長圖"
            } catch (_: IOException) {
                "無法儲存長圖，請確認儲存空間後再試"
            } catch (_: SecurityException) {
                "沒有權限寫入這個位置"
            } finally {
                saving = false
                if (!complete) withContext(NonCancellable + Dispatchers.IO) {
                    runCatching { DocumentsContract.deleteDocument(context.contentResolver, uri) }
                }
            }
            Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
        }
    }
    val profile = translation?.profile
    val config = translation?.config
    val paragraphCount = content?.paragraphs?.size ?: 0
    val translations = remember(content, profile, config) { mutableStateMapOf<Int, String>() }
    var showTranslation by remember(content, profile, config) { mutableStateOf(false) }
    var confirm by remember(content, profile, config) { mutableStateOf(false) }
    val close = { if (!saving) onClose() }
    PickerDialog(close) {
        val translated = showTranslation
        var attempt by remember { mutableIntStateOf(0) }
        var result by remember(content, translated, attempt) { mutableStateOf<Result<ThreadImage>?>(null) }
        LaunchedEffect(content, translated, attempt) {
            if (content == null) return@LaunchedEffect
            result = try {
                val text = if (translated) {
                    val request = checkNotNull(translation)
                    val selected = checkNotNull(request.profile)
                    translatePost(content.paragraphs, translations) { input, instructions ->
                        request.generate(selected, request.config, input, instructions)
                    }
                    translations.toMap()
                } else null
                Result.success(context.createThreadImage(platform, content, text))
            } catch (failure: IOException) {
                Result.failure(failure)
            }
        }
        val image = result?.getOrNull()
        Column(Modifier.padding(start = 20.dp, top = 16.dp, end = 12.dp, bottom = 12.dp)) {
            PickerHeader("長圖預覽", image?.let { "PNG · ${it.width} × ${it.height}" }, close)
            if (translation != null && paragraphCount > 0) {
                SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth().padding(top = 8.dp, end = 8.dp)) {
                    SegmentedButton(
                        selected = !translated,
                        onClick = { showTranslation = false },
                        enabled = !saving,
                        shape = SegmentedButtonDefaults.itemShape(0, 2),
                    ) { Text("原文") }
                    SegmentedButton(
                        selected = translated,
                        onClick = {
                            if (!translated) {
                                if (translations.size == paragraphCount) showTranslation = true
                                else confirm = true
                            }
                        },
                        enabled = !saving,
                        shape = SegmentedButtonDefaults.itemShape(1, 2),
                    ) { Text("繁中") }
                }
            }
        }
        if (image == null) {
            Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (result == null) {
                    if (translated && translations.size < paragraphCount) {
                        Text("正在翻譯 ${translations.size} / $paragraphCount 段…")
                    } else Text("正在產生長圖…")
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                } else {
                    Text(checkNotNull(result?.exceptionOrNull()?.message), color = MaterialTheme.colorScheme.error)
                    TextButton(onClick = { attempt++ }) { Text("重試") }
                }
            }
        } else {
            var full by remember { mutableStateOf(false) }
            BoxWithConstraints(
                Modifier.weight(1f).fillMaxWidth().padding(horizontal = 12.dp),
                contentAlignment = Alignment.Center,
            ) {
                val width = if (full) minOf(maxWidth, maxHeight * (image.width.toFloat() / image.height)) else maxWidth
                Column(Modifier.width(width).verticalScroll(rememberScrollState())) {
                    image.tiles.forEachIndexed { index, tile ->
                        Image(
                            tile.asImageBitmap(),
                            if (index == 0) "$platform 串文長圖，共 ${checkNotNull(content).entries.size} 則" else null,
                            modifier = Modifier.fillMaxWidth().aspectRatio(tile.width.toFloat() / tile.height),
                            contentScale = ContentScale.FillBounds,
                        )
                    }
                }
            }
            HorizontalDivider()
            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = { full = !full }, modifier = Modifier.weight(1f)) {
                    Text(if (full) "閱讀大小" else "看全圖")
                }
                IconButton(onClick = {
                    pending = image.file
                    save.launch(image.file.name)
                }, enabled = !saving) {
                    Icon(Icons.Outlined.Download, contentDescription = "儲存長圖")
                }
                Button(onClick = {
                    try {
                        context.sharePostFile(image.file, "image/png", "分享長圖")
                    } catch (_: ActivityNotFoundException) {
                        Toast.makeText(context, "找不到能分享圖片的應用程式", Toast.LENGTH_SHORT).show()
                    }
                }, enabled = !saving) {
                    Icon(Icons.Outlined.Share, contentDescription = null)
                    Text("分享長圖", Modifier.padding(start = 8.dp))
                }
            }
        }
    }
    if (confirm && translation != null) {
        val dismiss = { confirm = false }
        AlertDialog(
            onDismissRequest = dismiss,
            title = { Text("翻譯串文長圖") },
            text = {
                if (profile == null) {
                    Text("請在「設定 → API 管理 → 貼文整理」選擇 OpenAI 金鑰與文字模型。")
                } else {
                    Text("將串文、引用和文章的文字傳送到 ${profile.name}（${translation.config.model}），可能產生費用。圖片和個人備註不會送出。")
                }
            },
            confirmButton = {
                if (profile == null) TextButton(onClick = dismiss) { Text("關閉") }
                else TextButton(onClick = {
                    confirm = false
                    showTranslation = true
                }) { Text("送出") }
            },
            dismissButton = {
                if (profile != null) TextButton(onClick = dismiss) { Text("取消") }
            },
        )
    }
}
