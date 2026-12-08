package com.changyow.mediadler

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.DocumentsContract
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.documentfile.provider.DocumentFile
import com.changyow.mediadler.data.post.PostMarkdownDocument
import com.changyow.mediadler.data.post.readPostMarkdown
import com.changyow.mediadler.data.post.toDocument
import com.changyow.mediadler.ui.post.PostMarkdownView
import com.changyow.mediadler.ui.post.PostArchiveFolderView
import com.changyow.mediadler.ui.theme.MediaDlerTheme
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class PostMarkdownActivity : ComponentActivity() {
    private val previewDirectory by lazy { File(cacheDir, "post-previews/${UUID.randomUUID()}") }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val archiveId = intent.getStringExtra(ARCHIVE_ID)
        val folder = intent.data
        setContent {
            MediaDlerTheme {
                if (archiveId != null) ManagedArchive(archiveId)
                else if (folder != null) ExternalArchives(folder)
            }
        }
        if (archiveId == null && folder == null) finish()
    }

    override fun onDestroy() {
        super.onDestroy()
        previewDirectory.deleteRecursively()
    }

    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    private fun ManagedArchive(id: String) {
        val store = appContainer.postArchives
        val document by produceState<Result<PostMarkdownDocument>?>(null, id) {
            value = readDocument {
                checkNotNull(store.load(id)) { "找不到貼文備份" }.toDocument(store)
            }
        }
        val scope = rememberCoroutineScope()
        val messages = remember { SnackbarHostState() }
        var exporting by remember { mutableStateOf(false) }
        val writeExport: (Uri?, Boolean) -> Unit = { uri, withVideos ->
            if (uri != null) scope.launch {
                exporting = true
                var complete = false
                val result = try {
                    readDocument {
                        checkNotNull(contentResolver.openOutputStream(uri)) { "無法開啟匯出檔案" }.use { output ->
                            if (withVideos) store.exportZip(id, output)
                            else checkNotNull(store.markdownFile(id)) { "找不到貼文備份的 Markdown" }
                                .inputStream().use { it.copyTo(output) }
                        }
                        complete = true
                    }
                } finally {
                    exporting = false
                    if (!complete) withContext(NonCancellable + Dispatchers.IO) {
                        runCatching { DocumentsContract.deleteDocument(contentResolver, uri) }
                    }
                }
                messages.showSnackbar(if (result.isSuccess) "已匯出備份" else "匯出失敗，請再試一次")
            }
        }
        val exportZip = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) {
            writeExport(it, true)
        }
        val exportMarkdown = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/markdown")) {
            writeExport(it, false)
        }
        val withVideos = document?.getOrNull()?.attachments?.any { it.isVideo } == true
        Scaffold(
            topBar = {
                TopAppBar(
                    title = { Text("貼文備份") },
                    navigationIcon = { BackButton(::finish) },
                    actions = {
                        TextButton(
                            onClick = {
                                val name = "social-post-${id.take(8)}"
                                if (withVideos) exportZip.launch("$name.zip") else exportMarkdown.launch("$name.md")
                            },
                            enabled = document?.isSuccess == true && !exporting,
                        ) { Text(if (exporting) "匯出中…" else if (withVideos) "匯出 ZIP" else "匯出 Markdown") }
                    },
                )
            },
            snackbarHost = { SnackbarHost(messages) },
        ) { padding ->
            Box(Modifier.padding(padding).fillMaxSize()) { DocumentContent(document) }
        }
    }

    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    private fun ExternalArchives(folderUri: Uri) {
        val root = remember(folderUri) { DocumentFile.fromTreeUri(this, folderUri) }
        var folder by remember(root) { mutableStateOf(root) }
        var selected by remember(root) { mutableStateOf<DocumentFile?>(null) }
        val entries by produceState<Result<List<DocumentFile>>?>(null, folder) {
            value = null
            value = readDocument {
                checkNotNull(folder) { "無法開啟備份資料夾" }.listFiles()
                    .filter { it.isDirectory && it.name != "media" || it.isFile && it.name.orEmpty().endsWith(".md", true) }
                    .sortedWith(compareBy<DocumentFile> { !it.isDirectory }.thenBy { it.name })
            }
        }
        val document by produceState<Result<PostMarkdownDocument>?>(null, selected) {
            value = null
            selected?.let { file ->
                value = readDocument {
                    val images = File(previewDirectory, UUID.randomUUID().toString())
                    check(images.mkdirs()) { "無法建立圖片預覽" }
                    readPostMarkdown(contentResolver, file, images)
                }
            }
        }
        val back = {
            val parent = folder?.parentFile
            when {
                selected != null -> selected = null
                parent != null -> folder = parent
                else -> finish()
            }
        }
        BackHandler(onBack = back)
        Scaffold(topBar = {
            TopAppBar(
                title = { Text(if (selected != null) document?.getOrNull()?.title ?: "貼文備份" else folder?.name ?: "舊備份") },
                navigationIcon = { BackButton(back) },
            )
        }) { padding ->
            Box(Modifier.padding(padding).fillMaxSize()) {
                if (selected != null) DocumentContent(document)
                else when {
                    entries == null -> StatusContent(null)
                    entries?.isFailure == true -> StatusContent("無法讀取備份資料夾")
                    else -> PostArchiveFolderView(entries?.getOrNull().orEmpty()) { entry ->
                        if (entry.isDirectory) folder = entry else selected = entry
                    }
                }
            }
        }
    }

    @Composable
    private fun BackButton(onBack: () -> Unit) {
        IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回") }
    }

    @Composable
    private fun DocumentContent(result: Result<PostMarkdownDocument>?) {
        val document = result?.getOrNull()
        if (document != null) PostMarkdownView(document)
        else StatusContent(result?.exceptionOrNull()?.message)
    }

    @Composable
    private fun StatusContent(message: String?) {
        Box(Modifier.fillMaxSize().padding(20.dp), contentAlignment = Alignment.Center) {
            if (message == null) CircularProgressIndicator() else Text(message)
        }
    }

    private suspend fun <T> readDocument(block: suspend () -> T): Result<T> = withContext(Dispatchers.IO) {
        try {
            Result.success(block())
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Result.failure(error)
        }
    }

    companion object {
        private const val ARCHIVE_ID = "archiveId"

        fun intent(context: Context, id: String): Intent =
            Intent(context, PostMarkdownActivity::class.java).putExtra(ARCHIVE_ID, id)

        fun folderIntent(context: Context, uri: Uri): Intent =
            Intent(context, PostMarkdownActivity::class.java).setData(uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
}
