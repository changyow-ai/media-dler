package com.changyow.mediadler

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import com.changyow.mediadler.data.post.POST_ARTICLE_MARKDOWN_NAME
import com.changyow.mediadler.data.post.PostMarkdownDocument
import com.changyow.mediadler.data.post.PostMediaHit
import com.changyow.mediadler.data.post.PostMetadata
import com.changyow.mediadler.data.post.PublishedPostFiles
import com.changyow.mediadler.data.post.readArticle
import com.changyow.mediadler.data.post.writeExternalPostZip
import com.changyow.mediadler.data.post.readPostMarkdown
import com.changyow.mediadler.data.post.toDocument
import com.changyow.mediadler.data.post.writeMarkdownWithoutNotes
import com.changyow.mediadler.data.storage.requireSafChildren
import com.changyow.mediadler.ui.post.ArchiveLocation
import com.changyow.mediadler.ui.post.EditPostButton
import com.changyow.mediadler.ui.post.PostMarkdownView
import com.changyow.mediadler.ui.post.RelatedPostsButton
import com.changyow.mediadler.ui.post.suggestLabels
import com.changyow.mediadler.ui.theme.MediaDlerTheme
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

open class PostMarkdownActivity : ComponentActivity() {
    private val previewDirectory by lazy { File(cacheDir, "post-previews/${UUID.randomUUID()}") }
    private val matchInArticle get() = this !is OpenPostMarkdownActivity && intent.getBooleanExtra(MATCH_ARTICLE, false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val external = this is OpenPostMarkdownActivity
        val archiveId = if (external) null else intent.getStringExtra(ARCHIVE_ID)
        val publishedId = if (external) null else intent.getStringExtra(PUBLISHED_ID)
        val markdown = intent.data?.takeIf { it.scheme == "content" && (!external || intent.action == Intent.ACTION_VIEW) }
        val parent = if (external) null else intent.getStringExtra(PARENT_URI)?.let(Uri::parse)
        if (archiveId == null && markdown == null && publishedId == null) {
            finish()
            return
        }
        setContent {
            MediaDlerTheme {
                if (archiveId != null) ManagedArchive(archiveId)
                else if (publishedId != null) {
                    val result by produceState<Result<PublishedPostFiles>?>(null, publishedId) {
                        value = readDocument { appContainer.postArchivePublisher.publishedFiles(publishedId) }
                    }
                    val files = result?.getOrNull()
                    if (files == null) StatusContent(result?.exceptionOrNull()?.message)
                    else ExternalDocument(files.markdown, null, files)
                }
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
        var showingArticle by rememberSaveable(id) { mutableStateOf(matchInArticle) }
        var articleRequested by rememberSaveable(id) { mutableStateOf(matchInArticle) }
        var articleNumber by rememberSaveable(id) { mutableStateOf<Int?>(null) }
        var document by remember(id) { mutableStateOf<Result<PostMarkdownDocument>?>(null) }
        LaunchedEffect(id) {
            document = readDocument {
                checkNotNull(store.load(id)) { "找不到貼文備份" }.toDocument(store, appContainer.postArchivePublisher)
            }
        }
        val article by produceState<Result<PostMarkdownDocument>?>(null, id, articleRequested) {
            if (articleRequested) value = readDocument {
                checkNotNull(store.load(id)) { "找不到貼文備份" }
                    .readArticle(store, appContainer.postArchivePublisher, createPreviewDirectory())
            }
        }
        BackHandler(enabled = showingArticle) { showingArticle = false }
        val readerState = rememberSaveableStateHolder()
        val scope = rememberCoroutineScope()
        val messages = remember { SnackbarHostState() }
        var exporting by remember { mutableStateOf(false) }
        val writeExport: (Uri?, Boolean) -> Unit = { uri, asZip ->
            if (uri != null) scope.launch {
                exporting = true
                var complete = false
                val result = try {
                    readDocument {
                        checkNotNull(contentResolver.openOutputStream(uri)) { "無法開啟匯出檔案" }.use { output ->
                            if (asZip) store.exportZip(id, output)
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
        val opened = document?.getOrNull()
        val page = if (showingArticle) article?.selectedArticle(articleNumber) else document
        val asZip = opened?.let { it.articleTitle != null || it.attachments.any { item -> item.isVideo } } == true
        val name = "social-post-$id"
        var choosingFormat by remember { mutableStateOf(false) }
        Scaffold(
            topBar = {
                TopAppBar(
                    title = {
                        val title = page?.getOrNull()?.title ?: opened?.articleTitle?.takeIf { showingArticle }
                        Text(title ?: "貼文備份", maxLines = 1, overflow = TextOverflow.Ellipsis)
                    },
                    navigationIcon = { BackButton { if (showingArticle) showingArticle = false else finish() } },
                    actions = {
                        if (opened != null && !showingArticle) {
                            EditPostButton(opened, suggest = { current ->
                                suggestLabels(opened, current) { store.articleMarkdownFile(id)?.inputStream() }
                            }) { metadata, original ->
                                val saved = appContainer.postEdits.save(id, metadata, original)
                                document = Result.success(opened.edited(saved))
                            }
                        }
                        if (opened != null && (opened.text.isNotBlank() || opened.articleTitle != null)) {
                            RelatedPostsButton { it is ArchiveLocation.Managed && it.id == id }
                        }
                        Box {
                            TextButton(
                                onClick = {
                                    if (asZip) exportZip.launch("$name.zip") else choosingFormat = true
                                },
                                enabled = opened != null && !exporting,
                            ) { Text(if (exporting) "匯出中…" else if (asZip) "匯出 ZIP" else "匯出") }
                            DropdownMenu(expanded = choosingFormat, onDismissRequest = { choosingFormat = false }) {
                                DropdownMenuItem(text = { Text("匯出 ZIP") }, onClick = {
                                    choosingFormat = false
                                    exportZip.launch("$name.zip")
                                })
                                DropdownMenuItem(text = { Text("匯出 Markdown") }, onClick = {
                                    choosingFormat = false
                                    exportMarkdown.launch("$name.md")
                                })
                            }
                        }
                        ShareBackupButton(name, asZip, messages, enabled = document?.isSuccess == true && !exporting,
                            askNotes = opened?.note != null || opened?.articleTitle != null) { output, includeNotes ->
                            if (asZip) store.exportZip(id, output, includeNotes)
                            else checkNotNull(store.markdownFile(id)) { "找不到貼文備份的 Markdown" }.inputStream().use {
                                if (includeNotes) it.copyForShare(output) else writeMarkdownWithoutNotes(it, output)
                            }
                        }
                    },
                )
            },
            snackbarHost = { SnackbarHost(messages) },
        ) { padding ->
            Box(Modifier.padding(padding).fillMaxSize()) {
                readerState.SaveableStateProvider(if (showingArticle) articleNumber ?: 0 else -1) {
                    DocumentContent(page, showingArticle, articleNumber) {
                        articleNumber = it
                        articleRequested = true
                        showingArticle = true
                    }
                }
            }
        }
    }

    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    private fun ExternalDocument(markdown: Uri, parent: Uri?, published: PublishedPostFiles? = null) {
        val inCollection = parent != null || published != null
        var selectedFolder by rememberSaveable(markdown) { mutableStateOf<Uri?>(null) }
        var showingArticle by rememberSaveable(markdown) { mutableStateOf(matchInArticle) }
        var articleRequested by rememberSaveable(markdown) { mutableStateOf(matchInArticle) }
        var articleNumber by rememberSaveable(markdown) { mutableStateOf<Int?>(null) }
        var openArticleAfterPicking by rememberSaveable(markdown) { mutableStateOf(false) }
        val pickFolder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
            if (uri != null) {
                selectedFolder = DocumentsContract.buildDocumentUriUsingTree(uri, DocumentsContract.getTreeDocumentId(uri))
                if (openArticleAfterPicking) {
                    articleRequested = true
                    showingArticle = true
                }
            }
            openArticleAfterPicking = false
        }
        var files by remember(markdown, parent, selectedFolder) { mutableStateOf<Result<ExternalPost>?>(null) }
        LaunchedEffect(markdown, parent, selectedFolder) {
            files = readDocument {
                val displayName = contentResolver.query(markdown, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                    if (it.moveToFirst()) it.getString(0) else null
                }
                check(displayName?.endsWith(".md", ignoreCase = true) == true || intent.type in MARKDOWN_TYPES) { "無法辨識 Markdown 檔案" }
                val name = displayName ?: "貼文備份.md"
                val metadata = if (inCollection) appContainer.postEdits.external(markdown) else null
                if (published != null && selectedFolder == null) {
                    val document = readExternalMarkdown(markdown, name, published.videos)
                    return@readDocument ExternalPost(document, name, published.article, published.videos, metadata)
                }
                val folder = selectedFolder ?: parent
                val children = folder?.let { runCatching { contentResolver.requireSafChildren(it) }.getOrDefault(emptyList()) }.orEmpty()
                val siblings = children.takeIf { selectedFolder == null || it.any { item -> item.name == name && !item.isDirectory } }.orEmpty()
                val media = siblings.firstOrNull { it.name == "media" && it.isDirectory }
                val videos = media?.let { runCatching { contentResolver.requireSafChildren(it.uri) }.getOrDefault(emptyList()) }.orEmpty()
                    .filter { !it.isDirectory && SHARE_VIDEO_NAME.matches(it.name) }.associate { it.name to it.uri }
                val original = readExternalMarkdown(markdown, name, videos)
                val articleUri = original.articleTitle?.let {
                    siblings.firstOrNull { it.name == POST_ARTICLE_MARKDOWN_NAME && !it.isDirectory }?.uri
                }
                ExternalPost(original, name, articleUri, videos, metadata)
            }
        }
        val opened = files?.getOrNull()
        val article by produceState<Result<PostMarkdownDocument>?>(null, articleRequested, files) {
            value = null
            if (articleRequested && files != null) value = readDocument {
                val post = checkNotNull(opened) { "找不到貼文備份" }
                val uri = checkNotNull(post.articleUri) { "找不到文章 Markdown" }
                readExternalMarkdown(uri, POST_ARTICLE_MARKDOWN_NAME, post.videos)
            }
        }
        BackHandler(enabled = showingArticle) { showingArticle = false }
        val readerState = rememberSaveableStateHolder()
        val messages = remember { SnackbarHostState() }
        val document = if (showingArticle) article?.selectedArticle(articleNumber) else files?.map { it.document }
        val missingVideo = (opened?.document?.attachments.orEmpty() + article?.getOrNull()?.attachments.orEmpty())
            .any { it.isVideo && it.uri == null }
        Scaffold(
            topBar = {
                TopAppBar(
                    title = {
                        val title = document?.getOrNull()?.title ?: opened?.document?.articleTitle?.takeIf { showingArticle }
                        Text(title ?: "貼文備份", maxLines = 1, overflow = TextOverflow.Ellipsis)
                    },
                    navigationIcon = { BackButton { if (showingArticle) showingArticle = false else finish() } },
                    actions = {
                        if (inCollection && opened?.document?.sourceUrl != null) {
                            if (!showingArticle) {
                                EditPostButton(opened.document, suggest = { current ->
                                    suggestLabels(opened.document, current) {
                                        opened.articleUri?.let(contentResolver::openInputStream)
                                    }
                                }) { metadata, original ->
                                    val saved = appContainer.postEdits.save(markdown, metadata, original)
                                    files = Result.success(opened.copy(metadata = saved))
                                }
                            }
                            RelatedPostsButton { it is ArchiveLocation.External && it.document.markdownUri == markdown }
                        }
                        if (missingVideo || (showingArticle && article?.isFailure == true)) {
                            TextButton(onClick = { pickFolder.launch(null) }) {
                                Text(if (opened?.document?.articleTitle == null) "選擇影片資料夾" else "選擇備份資料夾")
                            }
                        }
                        if (opened != null && !missingVideo && (opened.document.articleTitle == null || opened.articleUri != null)) {
                            val withVideos = opened.document.attachments.any { it.isVideo }
                            val shareName = if (opened.filename == POST_ARTICLE_MARKDOWN_NAME) opened.filename.substringBeforeLast('.')
                                else opened.document.title
                            ShareBackupButton(shareName, withVideos || opened.articleUri != null, messages,
                                askNotes = opened.original.note != null || opened.articleUri != null,
                                confirmOriginal = opened.metadata != null) { output, includeNotes ->
                                copyExternalForShare(markdown, opened, output, includeNotes)
                            }
                        }
                    },
                )
            },
            snackbarHost = { SnackbarHost(messages) },
        ) { padding ->
            Box(Modifier.padding(padding).fillMaxSize()) {
                readerState.SaveableStateProvider(if (showingArticle) articleNumber ?: 0 else -1) {
                    DocumentContent(document, showingArticle, articleNumber) {
                        articleNumber = it
                        if (opened?.articleUri != null) {
                            articleRequested = true
                            showingArticle = true
                        } else {
                            openArticleAfterPicking = true
                            pickFolder.launch(null)
                        }
                    }
                }
            }
        }
    }

    private suspend fun readExternalMarkdown(uri: Uri, name: String, videos: Map<String, Uri>): PostMarkdownDocument {
        val images = createPreviewDirectory()
        val input = checkNotNull(contentResolver.openInputStream(uri)) { "無法開啟 Markdown" }
        return readPostMarkdown(input, name, images, videos::get)
    }

    private fun createPreviewDirectory(): File = File(previewDirectory, UUID.randomUUID().toString()).also {
        check(it.mkdirs()) { "無法建立圖片預覽" }
    }

    private data class ExternalPost(
        val original: PostMarkdownDocument,
        val filename: String,
        val articleUri: Uri?,
        val videos: Map<String, Uri>,
        val metadata: PostMetadata?,
    ) {
        val document = if (metadata == null) original else original.edited(metadata)
    }

    @Composable
    private fun ShareBackupButton(
        name: String,
        asZip: Boolean,
        messages: SnackbarHostState,
        askNotes: Boolean,
        enabled: Boolean = true,
        confirmOriginal: Boolean = false,
        write: suspend (OutputStream, Boolean) -> Unit,
    ) {
        val scope = rememberCoroutineScope()
        var sharing by remember { mutableStateOf(false) }
        var confirming by rememberSaveable { mutableStateOf(false) }
        val share: (Boolean) -> Unit = { includeNotes ->
            scope.launch {
                sharing = true
                val success = try {
                    val file = withContext(Dispatchers.IO) { stageShareFile(name, asZip) { write(it, includeNotes) } }
                    val uri = FileProvider.getUriForFile(this@PostMarkdownActivity, "$packageName.post-share", file)
                    val send = Intent(Intent.ACTION_SEND).apply {
                        type = if (asZip) "application/zip" else "text/markdown"
                        putExtra(Intent.EXTRA_STREAM, uri)
                        clipData = ClipData.newRawUri(file.name, uri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    startActivity(Intent.createChooser(send, if (asZip) "分享貼文存檔" else "分享 Markdown"))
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
        }
        if (confirming) {
            var shareNotes by rememberSaveable { mutableStateOf(false) }
            AlertDialog(
                onDismissRequest = { confirming = false },
                title = { Text(if (confirmOriginal) "分享外部原檔？" else "分享貼文備份") },
                text = {
                    Column {
                        if (confirmOriginal) Text("不會套用 App 內的編輯。")
                        if (askNotes) Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                            Checkbox(shareNotes, onCheckedChange = { shareNotes = it })
                            Text("包含個人備註")
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = {
                        confirming = false
                        share(shareNotes)
                    }) { Text("分享") }
                },
                dismissButton = { TextButton(onClick = { confirming = false }) { Text("取消") } },
            )
        }
        IconButton(
            enabled = enabled && !sharing,
            onClick = { if (confirmOriginal || askNotes) confirming = true else share(false) },
        ) {
            if (sharing) CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
            else Icon(Icons.Outlined.Share, contentDescription = "分享貼文備份")
        }
    }

    private suspend fun stageShareFile(name: String, asZip: Boolean, write: suspend (OutputStream) -> Unit): File {
        val root = File(cacheDir, "post-shares")
        check(root.mkdirs() || root.isDirectory) { "無法建立分享資料夾" }
        val staleBefore = System.currentTimeMillis() - SHARE_CACHE_AGE_MS
        root.listFiles().orEmpty().filter { it.name.startsWith("share-") && it.lastModified() < staleBefore }
            .forEach(File::deleteRecursively)
        val directory = Files.createTempDirectory(root.toPath(), "share-").toFile()
        val extension = if (asZip) "zip" else "md"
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
        post: ExternalPost,
        output: OutputStream,
        includeNotes: Boolean,
    ) {
        if (post.articleUri != null || post.document.attachments.any { it.isVideo }) {
            writeExternalPostZip(markdown, post.articleUri, post.videos, output, includeNotes)
        } else {
            checkNotNull(contentResolver.openInputStream(markdown)) { "找不到備份 Markdown" }.use {
                if (includeNotes) it.copyForShare(output) else writeMarkdownWithoutNotes(it, output)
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
    private fun DocumentContent(
        result: Result<PostMarkdownDocument>?,
        article: Boolean,
        articleNumber: Int?,
        onOpenArticle: (Int) -> Unit,
    ) {
        val document = result?.getOrNull()
        val target = this !is OpenPostMarkdownActivity && article == matchInArticle && (!article || articleNumber == null)
        if (document != null) PostMarkdownView(
            document, onOpenArticle,
            initialSection = if (target) intent.getIntExtra(MATCH_SECTION, -1) else -1,
            startMs = if (target) intent.getIntExtra(MATCH_START, 0) else 0,
        )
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
        private const val PUBLISHED_ID = "publishedId"
        private const val PARENT_URI = "postParentUri"
        private const val MATCH_SECTION = "matchSection"
        private const val MATCH_ARTICLE = "matchArticle"
        private const val MATCH_START = "matchStart"
        private const val SHARE_CACHE_AGE_MS = 24 * 60 * 60 * 1000L
        private val UNSAFE_SHARE_FILENAME = Regex("""[\\/:*?\"<>|\p{Cc}]""")
        private val SHARE_VIDEO_NAME = Regex("""video-[0-9]{2,}\.mp4""")
        private val MARKDOWN_TYPES = setOf("text/markdown", "text/x-markdown")

        fun intent(context: Context, id: String): Intent =
            Intent(context, PostMarkdownActivity::class.java).putExtra(ARCHIVE_ID, id)

        internal fun publishedIntent(context: Context, id: String): Intent =
            Intent(context, PostMarkdownActivity::class.java).putExtra(PUBLISHED_ID, id)

        internal fun atMatch(intent: Intent, hit: PostMediaHit): Intent = intent
            .putExtra(MATCH_SECTION, hit.section)
            .putExtra(MATCH_ARTICLE, hit.article)
            .putExtra(MATCH_START, hit.startMs?.toInt() ?: 0)

        fun documentIntent(context: Context, treeUri: Uri, parentUri: Uri, markdownUri: Uri): Intent {
            require(DocumentsContract.getTreeDocumentId(treeUri) == DocumentsContract.getTreeDocumentId(parentUri))
            return Intent(context, PostMarkdownActivity::class.java).setData(markdownUri).putExtra(PARENT_URI, parentUri.toString())
        }
    }
}

/** Android's file-open entry only accepts a granted content URI. */
class OpenPostMarkdownActivity : PostMarkdownActivity()

private fun PostMarkdownDocument.edited(metadata: PostMetadata) =
    copy(note = metadata.note, category = metadata.category, labels = metadata.labels)

private fun Result<PostMarkdownDocument>.selectedArticle(number: Int?): Result<PostMarkdownDocument> {
    if (number == null || isFailure) return this
    val article = getOrThrow().article(number) ?: return Result.failure(IllegalArgumentException("找不到這篇文章"))
    return Result.success(article)
}
