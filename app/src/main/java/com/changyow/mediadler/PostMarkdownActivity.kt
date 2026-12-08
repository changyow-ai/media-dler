package com.changyow.mediadler

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.OpenableColumns
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.outlined.Share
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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.documentfile.provider.DocumentFile
import com.changyow.mediadler.data.post.PostMarkdownDocument
import com.changyow.mediadler.data.post.readPostMarkdown
import com.changyow.mediadler.data.post.toDocument
import com.changyow.mediadler.ui.post.PostMarkdownView
import com.changyow.mediadler.ui.theme.MediaDlerTheme
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.util.UUID
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

open class PostMarkdownActivity : ComponentActivity() {
    private val previewDirectory by lazy { File(cacheDir, "post-previews/${UUID.randomUUID()}") }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val external = this is OpenPostMarkdownActivity
        val archiveId = if (external) null else intent.getStringExtra(ARCHIVE_ID)
        val markdown = intent.data?.takeIf { it.scheme == "content" && (!external || intent.action == Intent.ACTION_VIEW) }
        val parent = if (external) null else intent.getStringExtra(PARENT_URI)?.let(Uri::parse)
        if (archiveId == null && markdown == null) {
            finish()
            return
        }
        setContent {
            MediaDlerTheme {
                if (archiveId != null) ManagedArchive(archiveId)
                else if (markdown != null) ExternalDocument(markdown, parent)
            }
        }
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
        val name = "social-post-${id.take(8)}"
        Scaffold(
            topBar = {
                TopAppBar(
                    title = { Text("貼文備份") },
                    navigationIcon = { BackButton(::finish) },
                    actions = {
                        TextButton(
                            onClick = {
                                if (withVideos) exportZip.launch("$name.zip") else exportMarkdown.launch("$name.md")
                            },
                            enabled = document?.isSuccess == true && !exporting,
                        ) { Text(if (exporting) "匯出中…" else if (withVideos) "匯出 ZIP" else "匯出 Markdown") }
                        ShareBackupButton(name, withVideos, messages, enabled = document?.isSuccess == true && !exporting) { output ->
                            if (withVideos) store.exportZip(id, output)
                            else checkNotNull(store.markdownFile(id)) { "找不到貼文備份的 Markdown" }
                                .inputStream().use { it.copyForShare(output) }
                        }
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
    private fun ExternalDocument(markdown: Uri, parent: Uri?) {
        var selectedFolder by rememberSaveable(markdown) { mutableStateOf<Uri?>(null) }
        val pickFolder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
            if (uri != null) selectedFolder = DocumentsContract.buildDocumentUriUsingTree(uri, DocumentsContract.getTreeDocumentId(uri))
        }
        val document by produceState<Result<PostMarkdownDocument>?>(null, markdown, selectedFolder) {
            value = null
            value = readDocument {
                val name = contentResolver.query(markdown, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                    if (it.moveToFirst()) it.getString(0) else null
                }
                check(name?.endsWith(".md", ignoreCase = true) == true || intent.type in MARKDOWN_TYPES) { "無法辨識 Markdown 檔案" }
                val images = File(previewDirectory, UUID.randomUUID().toString())
                check(images.mkdirs()) { "無法建立圖片預覽" }
                readPostMarkdown(contentResolver, markdown, name ?: "貼文備份.md", images) {
                    val folder = selectedFolder ?: parent
                    if (folder == null) emptyMap()
                    else videosIn(folder, markdownName = name, verifyFolder = selectedFolder != null)
                }
            }
        }
        val messages = remember { SnackbarHostState() }
        val opened = document?.getOrNull()
        val videos = opened?.attachments?.filter { it.isVideo }?.map { it.uri }.orEmpty()
        Scaffold(
            topBar = {
                TopAppBar(
                    title = { Text(opened?.title ?: "貼文備份", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    navigationIcon = { BackButton(::finish) },
                    actions = {
                        if (videos.any { it == null }) {
                            TextButton(onClick = { pickFolder.launch(null) }) { Text("選擇影片資料夾") }
                        }
                        if (opened != null && videos.none { it == null }) {
                            ShareBackupButton(opened.title, videos.isNotEmpty(), messages) { output ->
                                copyExternalForShare(markdown, videos.distinct(), output, opened.title)
                            }
                        }
                    },
                )
            },
            snackbarHost = { SnackbarHost(messages) },
        ) { padding ->
            Box(Modifier.padding(padding).fillMaxSize()) {
                DocumentContent(document)
            }
        }
    }

    private fun videosIn(folder: Uri, markdownName: String?, verifyFolder: Boolean): Map<String, Uri> = runCatching {
        val children = documentChildren(folder)
        if (verifyFolder && children.none { it.name == markdownName && !it.directory }) return emptyMap()
        val media = children.firstOrNull { it.name == "media" && it.directory } ?: return emptyMap()
        documentChildren(media.uri).filter { !it.directory && SHARE_VIDEO_NAME.matches(it.name) }.associate { it.name to it.uri }
    }.getOrDefault(emptyMap())

    private fun documentChildren(folder: Uri): List<ChildDocument> {
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(folder, DocumentsContract.getDocumentId(folder))
        val columns = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE)
        return contentResolver.query(children, columns, null, null, null)?.use { rows ->
            buildList {
                while (rows.moveToNext()) {
                    val name = rows.getString(1) ?: continue
                    val uri = DocumentsContract.buildDocumentUriUsingTree(folder, rows.getString(0))
                    add(ChildDocument(name, uri, rows.getString(2) == Document.MIME_TYPE_DIR))
                }
            }
        }.orEmpty()
    }

    private data class ChildDocument(val name: String, val uri: Uri, val directory: Boolean)

    @Composable
    private fun ShareBackupButton(
        name: String,
        withVideos: Boolean,
        messages: SnackbarHostState,
        enabled: Boolean = true,
        write: suspend (OutputStream) -> Unit,
    ) {
        val scope = rememberCoroutineScope()
        var sharing by remember { mutableStateOf(false) }
        IconButton(
            enabled = enabled && !sharing,
            onClick = {
                scope.launch {
                    sharing = true
                    val success = try {
                        val file = withContext(Dispatchers.IO) { stageShareFile(name, withVideos, write) }
                        val uri = FileProvider.getUriForFile(this@PostMarkdownActivity, "$packageName.post-share", file)
                        val send = Intent(Intent.ACTION_SEND).apply {
                            type = if (withVideos) "application/zip" else "text/markdown"
                            putExtra(Intent.EXTRA_STREAM, uri)
                            clipData = ClipData.newRawUri(file.name, uri)
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                        startActivity(Intent.createChooser(send, if (withVideos) "分享貼文存檔" else "分享 Markdown"))
                        true
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        false
                    } finally {
                        sharing = false
                    }
                    if (!success) messages.showSnackbar("無法分享貼文備份，請確認檔案後再試")
                }
            },
        ) {
            if (sharing) CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
            else Icon(Icons.Outlined.Share, contentDescription = "分享貼文備份")
        }
    }

    private suspend fun stageShareFile(name: String, withVideos: Boolean, write: suspend (OutputStream) -> Unit): File {
        val root = File(cacheDir, "post-shares")
        check(root.mkdirs() || root.isDirectory) { "無法建立分享資料夾" }
        val staleBefore = System.currentTimeMillis() - SHARE_CACHE_AGE_MS
        root.listFiles().orEmpty().filter { it.name.startsWith("share-") && it.lastModified() < staleBefore }
            .forEach(File::deleteRecursively)
        val directory = Files.createTempDirectory(root.toPath(), "share-").toFile()
        val extension = if (withVideos) "zip" else "md"
        val destination = File(directory, "${safeShareName(name)}.$extension")
        var complete = false
        try {
            destination.outputStream().buffered().use { write(it) }
            complete = true
            return destination
        } finally {
            if (!complete) directory.deleteRecursively()
        }
    }

    private suspend fun copyExternalForShare(
        markdown: Uri,
        videos: List<Uri?>,
        output: OutputStream,
        title: String = "post",
    ) {
        val input = checkNotNull(contentResolver.openInputStream(markdown)) { "找不到貼文備份的 Markdown" }
        input.use {
            if (videos.isEmpty()) {
                input.copyForShare(output)
                return
            }
            ZipOutputStream(output).use { zip ->
                zip.putNextEntry(ZipEntry("${safeShareName(title)}.md"))
                input.copyForShare(zip)
                zip.closeEntry()
                zip.setLevel(Deflater.NO_COMPRESSION)
                for (attachment in videos) {
                    val uri = checkNotNull(attachment) { "找不到貼文備份的影片" }
                    val name = DocumentFile.fromSingleUri(this, uri)?.name?.takeIf(SHARE_VIDEO_NAME::matches)
                    checkNotNull(name) { "無法確認貼文影片檔名" }
                    zip.putNextEntry(ZipEntry("media/$name"))
                    checkNotNull(contentResolver.openInputStream(uri)) { "無法開啟貼文影片" }.use { it.copyForShare(zip) }
                    zip.closeEntry()
                }
            }
        }
    }

    private fun safeShareName(name: String): String =
        name.replace(UNSAFE_SHARE_FILENAME, "_").trim().take(80).ifBlank { "貼文備份" }

    private suspend fun InputStream.copyForShare(output: OutputStream) {
        val context = currentCoroutineContext()
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        while (true) {
            context.ensureActive()
            val count = read(buffer)
            if (count < 0) return
            output.write(buffer, 0, count)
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
        private const val PARENT_URI = "postParentUri"
        private const val SHARE_CACHE_AGE_MS = 24 * 60 * 60 * 1000L
        private val UNSAFE_SHARE_FILENAME = Regex("""[\\/:*?\"<>|\p{Cc}]""")
        private val SHARE_VIDEO_NAME = Regex("""video-[0-9]{2,}\.mp4""")
        private val MARKDOWN_TYPES = setOf("text/markdown", "text/x-markdown")

        fun intent(context: Context, id: String): Intent =
            Intent(context, PostMarkdownActivity::class.java).putExtra(ARCHIVE_ID, id)

        fun documentIntent(context: Context, treeUri: Uri, parentUri: Uri, markdownUri: Uri): Intent {
            require(DocumentsContract.getTreeDocumentId(treeUri) == DocumentsContract.getTreeDocumentId(parentUri))
            return Intent(context, PostMarkdownActivity::class.java).setData(markdownUri).putExtra(PARENT_URI, parentUri.toString())
        }
    }
}

/** Android's file-open entry only accepts a granted content URI. */
class OpenPostMarkdownActivity : PostMarkdownActivity()
