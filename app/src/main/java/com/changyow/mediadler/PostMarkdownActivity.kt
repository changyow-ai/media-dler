package com.changyow.mediadler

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
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.outlined.FindInPage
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
import com.changyow.mediadler.ui.picker.SavedThreadImageDialog
import com.changyow.mediadler.ui.post.ArchiveLocation
import com.changyow.mediadler.ui.post.EditPostButton
import com.changyow.mediadler.ui.post.PostMarkdownView
import com.changyow.mediadler.ui.post.RelatedPostsButton
import com.changyow.mediadler.ui.post.SEMANTIC_PASSAGE
import com.changyow.mediadler.ui.post.suggestLabels
import com.changyow.mediadler.ui.theme.MediaDlerTheme
import java.io.File
import java.io.InputStream
import java.io.OutputStream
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
        Reader(
            page, showingArticle, articleNumber, opened?.articleTitle, messages,
            linkedArticle = article,
            requestArticle = { articleRequested = true },
            onBack = { if (showingArticle) showingArticle = false else finish() },
            onOpenArticle = {
                articleNumber = it
                articleRequested = true
                showingArticle = true
            },
        ) { previewThread ->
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
                val zipOnly = asZip && previewThread == null
                TextButton(
                    onClick = {
                        if (zipOnly) exportZip.launch("$name.zip") else choosingFormat = true
                    },
                    enabled = opened != null && !exporting,
                ) { Text(if (exporting) "匯出中…" else if (zipOnly) "匯出 ZIP" else "匯出") }
                DropdownMenu(expanded = choosingFormat, onDismissRequest = { choosingFormat = false }) {
                    DropdownMenuItem(text = { Text("匯出 ZIP") }, onClick = {
                        choosingFormat = false
                        exportZip.launch("$name.zip")
                    })
                    if (!asZip) DropdownMenuItem(text = { Text("匯出 Markdown") }, onClick = {
                        choosingFormat = false
                        exportMarkdown.launch("$name.md")
                    })
                    if (previewThread != null) DropdownMenuItem(text = { Text("匯出長圖 PNG") }, onClick = {
                        choosingFormat = false
                        previewThread()
                    })
                }
            }
            SharePostButton(name, asZip, messages, previewThread,
                enabled = document?.isSuccess == true && !exporting,
                askNotes = opened?.note != null || opened?.articleTitle != null) { output, includeNotes ->
                if (asZip) store.exportZip(id, output, includeNotes)
                else checkNotNull(store.markdownFile(id)) { "找不到貼文備份的 Markdown" }.inputStream().use {
                    if (includeNotes) it.copyForShare(output) else writeMarkdownWithoutNotes(it, output)
                }
            }
        }
    }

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
        val messages = remember { SnackbarHostState() }
        val document = if (showingArticle) article?.selectedArticle(articleNumber) else files?.map { it.document }
        val missingVideo = (opened?.document?.attachments.orEmpty() + article?.getOrNull()?.attachments.orEmpty())
            .any { it.isVideo && it.uri == null }
        Reader(
            document, showingArticle, articleNumber, opened?.document?.articleTitle, messages,
            linkedArticle = article,
            requestArticle = { articleRequested = true },
            onBack = { if (showingArticle) showingArticle = false else finish() },
            onOpenArticle = {
                articleNumber = it
                if (opened?.articleUri != null) {
                    articleRequested = true
                    showingArticle = true
                } else {
                    openArticleAfterPicking = true
                    pickFolder.launch(null)
                }
            },
        ) { previewThread ->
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
            if (opened != null) {
                val withVideos = opened.document.attachments.any { it.isVideo }
                val shareName = if (opened.filename == POST_ARTICLE_MARKDOWN_NAME) opened.filename.substringBeforeLast('.')
                    else opened.document.title
                SharePostButton(shareName, withVideos || opened.articleUri != null, messages, previewThread,
                    canShareBackup = !missingVideo && (opened.document.articleTitle == null || opened.articleUri != null),
                    askNotes = opened.original.note != null || opened.articleUri != null,
                    confirmOriginal = opened.metadata != null) { output, includeNotes ->
                    copyExternalForShare(markdown, opened, output, includeNotes)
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
    private fun SharePostButton(
        name: String,
        asZip: Boolean,
        messages: SnackbarHostState,
        previewThread: (() -> Unit)?,
        askNotes: Boolean,
        canShareBackup: Boolean = true,
        enabled: Boolean = true,
        confirmOriginal: Boolean = false,
        write: suspend (OutputStream, Boolean) -> Unit,
    ) {
        if (!canShareBackup && previewThread == null) return
        var menu by remember { mutableStateOf(false) }
        val scope = rememberCoroutineScope()
        var sharing by remember { mutableStateOf(false) }
        var confirming by rememberSaveable { mutableStateOf(false) }
        val share: (Boolean) -> Unit = { includeNotes ->
            scope.launch {
                sharing = true
                val success = try {
                    val (extension, mimeType, title) = if (asZip) {
                        Triple("zip", "application/zip", "分享貼文存檔")
                    } else {
                        Triple("md", "text/markdown", "分享 Markdown")
                    }
                    val file = withContext(Dispatchers.IO) {
                        stagePostShare(name, extension) { write(it, includeNotes) }
                    }
                    sharePostFile(file, mimeType, title)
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
        fun shareBackup() {
            if (confirmOriginal || askNotes) confirming = true else share(false)
        }
        Box {
            IconButton(
                enabled = enabled && !sharing,
                onClick = {
                    when {
                        previewThread == null -> shareBackup()
                        !canShareBackup -> previewThread()
                        else -> menu = true
                    }
                },
            ) {
                if (sharing) CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
                else Icon(Icons.Outlined.Share, contentDescription = when {
                    previewThread == null -> "分享貼文備份"
                    !canShareBackup -> "分享長圖"
                    else -> "分享"
                })
            }
            if (previewThread != null) DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                DropdownMenuItem(text = { Text("分享貼文備份") }, onClick = {
                    menu = false
                    shareBackup()
                })
                DropdownMenuItem(text = { Text("分享長圖") }, onClick = {
                    menu = false
                    previewThread()
                })
            }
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

    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    private fun Reader(
        result: Result<PostMarkdownDocument>?,
        article: Boolean,
        articleNumber: Int?,
        articleTitle: String?,
        messages: SnackbarHostState,
        linkedArticle: Result<PostMarkdownDocument>?,
        requestArticle: () -> Unit,
        onBack: () -> Unit,
        onOpenArticle: (Int) -> Unit,
        actions: @Composable (previewThread: (() -> Unit)?) -> Unit,
    ) {
        val document = result?.getOrNull()
        val target = this !is OpenPostMarkdownActivity && article == matchInArticle && (!article || articleNumber == null)
        val readerState = rememberSaveableStateHolder()
        readerState.SaveableStateProvider(if (article) articleNumber ?: 0 else -1) {
            var searching by rememberSaveable { mutableStateOf(false) }
            var image by rememberSaveable { mutableStateOf(false) }
            val thread = document?.takeIf { it.entries.size > 1 }
            if (image && thread != null) SavedThreadImageDialog(thread, linkedArticle) { image = false }
            val previewThread = thread?.let {
                {
                    if (it.articleTitle != null) requestArticle()
                    image = true
                }
            }
            Scaffold(
                topBar = {
                    if (!searching || document == null) TopAppBar(
                        title = {
                            val title = document?.title ?: articleTitle?.takeIf { article }
                            Text(title ?: "貼文備份", maxLines = 1, overflow = TextOverflow.Ellipsis)
                        },
                        navigationIcon = { BackButton(onBack) },
                        actions = {
                            if (document != null) IconButton(onClick = { searching = true }) {
                                Icon(Icons.Outlined.FindInPage, contentDescription = "篇內搜尋")
                            }
                            actions(previewThread)
                        },
                    )
                },
                snackbarHost = { SnackbarHost(messages) },
            ) { padding ->
                Box(Modifier.padding(padding).consumeWindowInsets(padding).fillMaxSize()) {
                    if (document != null) PostMarkdownView(
                        document, onOpenArticle,
                        initialSection = if (target) intent.getIntExtra(MATCH_SECTION, -1) else -1,
                        startMs = if (target) intent.getIntExtra(MATCH_START, 0) else 0,
                        terms = if (target) intent.getStringArrayListExtra(MATCH_TERMS).orEmpty() else emptyList(),
                        semantic = target && intent.getBooleanExtra(MATCH_SEMANTIC, false),
                        searching = searching,
                        onCloseSearch = { searching = false },
                    )
                    else StatusContent(result?.exceptionOrNull()?.message)
                }
            }
        }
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
        private const val MATCH_SEMANTIC = "matchSemantic"
        private const val MATCH_TERMS = "matchTerms"
        private const val MATCH_ARTICLE = "matchArticle"
        private const val MATCH_START = "matchStart"
        private val SHARE_VIDEO_NAME = Regex("""video-[0-9]{2,}\.mp4""")
        private val MARKDOWN_TYPES = setOf("text/markdown", "text/x-markdown")

        fun intent(context: Context, id: String): Intent =
            Intent(context, PostMarkdownActivity::class.java).putExtra(ARCHIVE_ID, id)

        internal fun publishedIntent(context: Context, id: String): Intent =
            Intent(context, PostMarkdownActivity::class.java).putExtra(PUBLISHED_ID, id)

        internal fun atMatch(intent: Intent, hit: PostMediaHit?, searchTerms: List<String>): Intent {
            if (hit != null) {
                intent.putExtra(MATCH_SECTION, hit.section)
                    .putExtra(MATCH_ARTICLE, hit.article)
                    .putExtra(MATCH_SEMANTIC, hit.label == SEMANTIC_PASSAGE)
                    .putExtra(MATCH_START, hit.startMs?.toInt() ?: 0)
            }
            val terms = hit?.terms ?: searchTerms
            if (terms.isNotEmpty()) intent.putStringArrayListExtra(MATCH_TERMS, ArrayList(terms))
            return intent
        }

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
