package com.changyow.mediadler.data.post

import com.changyow.mediadler.data.post.PostArchiveStore.Companion.MARKDOWN_NAME
import com.changyow.mediadler.data.post.PostArchiveStore.Companion.MEDIA_PATH
import com.changyow.mediadler.data.post.PostArchiveStore.Companion.METADATA_NAME
import com.changyow.mediadler.data.storage.sha256
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.security.MessageDigest
import java.time.DateTimeException
import java.util.Base64
import java.util.UUID
import java.util.zip.CRC32
import java.util.zip.CheckedInputStream
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

internal object PostArchiveZip {
    private const val VERSION = 2
    private const val MAX_MANIFEST_BYTES = 16 * 1024 * 1024
    private const val MAX_SHARE_MARKDOWN_MIB = 64L
    private val headerJson = Json { ignoreUnknownKeys = true }

    data class Source(
        val archive: PostArchive,
        val directory: File,
        val source: String,
        val originalId: String? = archive.originalId ?: archive.id,
        val version: String? = originalId?.let { "$it/${archive.createdAt}" },
    )

    @Serializable
    data class Item(
        val directory: String,
        val archive: PostArchive,
        val source: String,
        val originalId: String?,
        val version: String?,
        val sha256: Map<String, String>,
    ) {
        fun matches(archive: PostArchive, hashes: Map<String, String>): Boolean {
            val id = archive.originalId ?: archive.id
            return this.archive.id == id && this.archive.createdAt == archive.createdAt &&
                (version == null || originalId == id && version == "$id/${archive.createdAt}") &&
                this.archive.sourceUrl == archive.sourceUrl && this.archive.metadata == archive.metadata && sha256 == hashes
        }

        fun path(name: String) = if (directory.isEmpty()) name else "$directory/$name"
    }

    @Serializable
    data class Failure(val source: String, val originalId: String?, val reason: String)

    @Serializable
    data class Manifest(
        val version: Int,
        val backupId: String,
        val createdAt: Long,
        val count: Int,
        val items: List<Item>,
        val unreadable: List<Failure>,
    )

    class Import(
        val items: List<Item>,
        val unreadable: List<Failure>,
        val restore: suspend (Item, File) -> PostArchive,
    )

    @Serializable
    private data class Header(val version: Int)

    @Serializable
    private data class LegacyManifest(val version: Int, val archive: PostArchive, val sha256: Map<String, String>)

    private val PostArchive.metadata get() = PostMetadata(note, category, labels)

    private data class Identity(
        val id: String, val version: String, val sourceUrl: String, val metadata: PostMetadata,
        val hashes: Map<String, String>,
    )

    private fun PostArchive.paths() = buildList {
        add(MARKDOWN_NAME)
        if (article != null) add(POST_ARTICLE_MARKDOWN_NAME)
        for (item in media) if (item.isVideo) add(item.relativePath)
        if (canRepair && article != null) {
            val embedded = media.mapTo(mutableSetOf()) { it.relativePath }
            for (slot in attachments) {
                val item = slot.file ?: continue
                if (item.relativePath !in embedded) add(item.relativePath)
            }
        }
    }

    suspend fun write(archive: PostArchive, directory: File, output: OutputStream) {
        val manifest = writeLibrary(listOf(Source(archive, directory, "App 內")), output)
        check(manifest.count == 1) { manifest.unreadable.single().reason }
    }

    suspend fun writeLibrary(
        sources: List<Source>,
        output: OutputStream,
        unreadable: List<Failure> = emptyList(),
        includeNotes: Boolean = true,
    ): Manifest {
        val failures = unreadable.toMutableList()
        val files = mutableListOf<Pair<Item, File>>()
        val seen = mutableSetOf<Identity>()
        for (source in sources) {
            currentCoroutineContext().ensureActive()
            val archive = source.archive.forExport()
            val exported = if (includeNotes) archive else archive.copy(note = null, publicationNote = null)
            val hashes = try {
                val content = fileHashes(archive, source.directory, source.originalId, source.version)
                if (source.originalId != null && source.version != null &&
                    !seen.add(Identity(source.originalId, source.version, archive.sourceUrl, archive.metadata, content))
                ) continue
                if (includeNotes) content else content.mapValues { (path, hash) ->
                    if (path.endsWith(".md")) writeFile(exported, source.directory, path, false, null) else hash
                }
            } catch (error: IOException) {
                val reason = error.message?.takeIf { it.startsWith("無法讀取 ") || it == "備份內容無效" }
                failures += Failure(source.source, source.originalId?.takeIf(archiveUuid::matches), reason ?: "無法讀取貼文")
                continue
            }
            val item = Item("posts/${files.size + 1}", exported, source.source, source.originalId, source.version, hashes)
            files += item to source.directory
        }
        val manifest = Manifest(VERSION, UUID.randomUUID().toString(), System.currentTimeMillis(),
            files.size, files.map { it.first }, failures)
        val metadata = Json.encodeToString(manifest).toByteArray()
        check(metadata.size <= MAX_MANIFEST_BYTES) { "貼文備份清單過大" }
        ZipOutputStream(output.buffered()).use { zip ->
            for ((item, directory) in files) {
                for ((path, expected) in item.sha256) {
                    zip.setLevel(if (path.startsWith("media/")) Deflater.NO_COMPRESSION else Deflater.DEFAULT_COMPRESSION)
                    zip.putNextEntry(ZipEntry(item.path(path)))
                    val actual = writeFile(item.archive, directory, path, includeNotes, zip)
                    check(actual == expected) { "匯出期間檔案已變更 $path" }
                    zip.closeEntry()
                }
            }
            zip.setLevel(Deflater.DEFAULT_COMPRESSION)
            zip.putNextEntry(ZipEntry(METADATA_NAME))
            zip.write(metadata)
            zip.closeEntry()
        }
        return manifest
    }

    suspend fun hashes(archive: PostArchive, directory: File): Map<String, String> =
        fileHashes(archive.forExport(), directory, originalId = archive.originalId, version = null)

    private suspend fun fileHashes(
        archive: PostArchive, directory: File, originalId: String?, version: String?,
    ): Map<String, String> {
        try {
            archive.validate(originalId, version)
        } catch (error: IllegalArgumentException) {
            throw IOException("備份內容無效", error)
        }
        return archive.paths().associateWith { path ->
            try {
                writeFile(archive, directory, path, true, null)
            } catch (error: IOException) {
                throw IOException("無法讀取 $path", error)
            }
        }
    }

    private suspend fun writeFile(
        archive: PostArchive, directory: File, path: String, includeNotes: Boolean, output: OutputStream?,
    ): String {
        val file = File(directory, path)
        if (!file.isFile || file.length() == 0L) throw IOException("找不到備份檔案 $path")
        if (!includeNotes && path == MARKDOWN_NAME) {
            return generatedHash(output) { PostArchiveMarkdown.write(archive, directory, it) }
        }
        if (!includeNotes && path == POST_ARTICLE_MARKDOWN_NAME) {
            return generatedHash(output) { writeMarkdownWithoutNotes(file.inputStream(), it) }
        }
        return file.inputStream().use {
            if (output == null) Base64.getEncoder().encodeToString(it.sha256()) else it.copyAndHash(output, file.length())
        }
    }

    suspend fun generatedHash(output: OutputStream?, write: suspend (OutputStream) -> Unit): String {
        val digest = MessageDigest.getInstance("SHA-256")
        write(object : OutputStream() {
            override fun write(value: Int) {
                digest.update(value.toByte())
                output?.write(value)
            }
            override fun write(bytes: ByteArray, offset: Int, count: Int) {
                digest.update(bytes, offset, count)
                output?.write(bytes, offset, count)
            }
        })
        return Base64.getEncoder().encodeToString(digest.digest())
    }

    fun inspect(zip: ZipFile): Manifest {
        val entry = requireNotNull(zip.getEntry(METADATA_NAME)) { "備份缺少 archive.json" }
        require(entry.size in 1L..MAX_MANIFEST_BYTES.toLong()) { "備份清單大小異常" }
        val bytes = ByteArray(entry.size.toInt())
        zip.getInputStream(entry).use { stream ->
            DataInputStream(stream).readFully(bytes)
            require(stream.read() == -1 && CRC32().apply { update(bytes) }.value == entry.crc) { "備份清單損壞" }
        }
        val text = bytes.decodeToString(throwOnInvalidSequence = true)
        val header = headerJson.decodeFromString<Header>(text)
        val manifest = when (header.version) {
            1 -> {
                val legacy = Json.decodeFromString<LegacyManifest>(text)
                val post = legacy.archive.forExport()
                val item = Item("", post, "App 內", post.id, "${post.id}/${post.createdAt}", legacy.sha256)
                Manifest(1, post.id, post.createdAt, 1, listOf(item), emptyList())
            }
            VERSION -> Json.decodeFromString<Manifest>(text)
            else -> throw IllegalArgumentException("不支援這個 ZIP 備份版本")
        }
        require(archiveUuid.matches(manifest.backupId) && manifest.createdAt >= 0 && manifest.count == manifest.items.size) {
            "備份清單無效"
        }
        val expected = mutableSetOf(METADATA_NAME)
        for ((index, item) in manifest.items.withIndex()) {
            val post = item.archive
            require(manifest.version == 1 || item.directory == "posts/${index + 1}") { "備份目錄無效" }
            post.validate(item.originalId, item.version)
            val paths = post.paths()
            require(item.sha256.keys == paths.toSet()) { "檔案清單與貼文不符" }
            for (path in paths) require(expected.add(item.path(path))) { "備份清單含重複路徑" }
        }
        for (file in zip.entries()) {
            require(expected.remove(file.name)) { "ZIP 含有重複或非貼文檔案" }
        }
        return manifest
    }

    fun openBackup(zip: ZipFile): Import {
        val manifest = inspect(zip)
        return Import(manifest.items, manifest.unreadable) { item, directory -> restore(zip, item, directory) }
    }

    suspend fun openShare(zip: ZipFile, staged: File): Import {
        val names = mutableSetOf<String>()
        for (entry in zip.entries()) {
            require(names.add(entry.name)) { "ZIP 含有重複檔案" }
        }
        val markdown = requireNotNull(zip.getEntry(MARKDOWN_NAME)) { "備份缺少 post.md" }
        val captured = readStagedPost(staged, markdown.time) { path ->
            require(names.remove(path)) { missingFiles(listOf(path)) }
            val entry = checkNotNull(zip.getEntry(path))
            if (path.endsWith(".md")) require(entry.size <= MAX_SHARE_MARKDOWN_MIB * 1024 * 1024) {
                "$path 超過舊版分享包的 $MAX_SHARE_MARKDOWN_MIB MiB 匯入上限"
            }
            val file = File(staged, path)
            extract(zip, entry, file)
            if (path == MARKDOWN_NAME) {
                val header = readIndexedArchiveHeader(file.inputStream(), 256_000)
                require(header.isPostBackup) { "無法辨識 post.md 為貼文備份" }
            }
            file
        }
        require(names.isEmpty()) { "ZIP 含有非貼文檔案" }
        val archive = captured.archive
        val hashes = fileHashes(archive, staged, captured.originalId, captured.version)
        val item = Item("", archive, "單篇分享包", captured.originalId, captured.version, hashes)
        return Import(listOf(item), emptyList()) { _, directory ->
            for (file in checkNotNull(staged.listFiles())) {
                Files.move(file.toPath(), File(directory, file.name).toPath())
            }
            archive
        }
    }

    suspend fun restore(input: InputStream, directory: File): PostArchive =
        withPostZip(input, directory) { backup ->
            require(backup.items.size == 1) { "請選擇單篇貼文備份" }
            backup.restore(backup.items.single(), directory)
        }

    suspend fun restore(zip: ZipFile, item: Item, directory: File): PostArchive {
        val context = currentCoroutineContext()
        val archive = item.archive
        val paths = archive.paths()
        val files = paths.associateWith { zip.getEntry(item.path(it)) }
        val missing = files.filterValues { it == null }.keys
        require(missing.isEmpty()) { missingFiles(missing) }
        if (archive.media.isNotEmpty() || paths.any { it.startsWith("media/") }) {
            check(File(directory, "media").mkdir()) { "無法建立附件資料夾" }
        }
        for ((path, entry) in files) {
            context.ensureActive()
            val hash = extract(zip, checkNotNull(entry), File(directory, path))
            require(hash == item.sha256[path]) { "檔案校驗失敗 $path" }
        }
        val images = archive.mainMedia.filterNot(PostArchiveMedia::isVideo)
        if (images.isNotEmpty()) restoreImages(directory, images)
        if (archive.entries.isNotEmpty()) {
            val hash = generatedHash(null) { PostArchiveMarkdown.write(archive, directory, it) }
            require(hash == item.sha256[MARKDOWN_NAME]) { "串文內容或附件位置與 $MARKDOWN_NAME 不符" }
        }
        return archive
    }

    private fun missingFiles(paths: Collection<String>) = "備份缺少" + paths.joinToString("、") {
        if (it.endsWith(".mp4")) "影片 $it" else " $it"
    }

    private suspend fun extract(zip: ZipFile, entry: ZipEntry, file: File): String {
        require(entry.size > 0L) { "檔案內容不完整 ${entry.name}" }
        require(entry.size <= checkNotNull(file.parentFile).usableSpace) { "儲存空間不足，無法還原貼文" }
        try {
            return CheckedInputStream(zip.getInputStream(entry), CRC32()).use { stream ->
                val hash = file.outputStream().use { stream.copyAndHash(it, entry.size) }
                require(stream.checksum.value == entry.crc) { "檔案校驗失敗 ${entry.name}" }
                hash
            }
        } catch (error: IOException) {
            throw IOException("無法還原 ${entry.name}", error)
        }
    }

    private fun PostArchive.validate(originalId: String?, version: String?) {
        require(archiveUuid.matches(id) && this == forExport() && createdAt >= 0 &&
            isWebLink(sourceUrl) && (originalId == null || archiveUuid.matches(originalId)) &&
            (version == null || originalId == id && version == "$id/$createdAt")
        ) { "貼文識別碼或來源無效" }
        labels.validate()
        require(importedMediaWarning == null || MEDIA_WARNING.matches("> $importedMediaWarning")) { "貼文附件狀態無效" }
        validateThread()
        val mediaByPath = media.associateBy { it.relativePath }
        require(mediaByPath.size == media.size && mediaByPath.all { (path, item) ->
            MEDIA_PATH.matches(path) && if (item.isVideo) {
                path.startsWith("media/video-") && path.endsWith(".mp4") && item.mimeType == "video/mp4"
            } else {
                path.startsWith("media/image-") && item.mimeType.startsWith("image/")
            }
        } && article?.mediaPaths.orEmpty().all { mediaByPath[it]?.isVideo == true }) { "備份附件清單無效" }
        val filesBySlot = attachments.mapNotNull { it.file }
        require(filesBySlot.distinctBy { it.relativePath }.size == filesBySlot.size && attachments.all { slot ->
            val file = slot.file ?: return@all true
            val path = file.relativePath
            slot.selected && file.isVideo == (slot.kind == PostMediaKind.VIDEO) &&
                (mediaByPath[path] == file || article != null && path !in mediaByPath && MEDIA_PATH.matches(path) &&
                    path.startsWith("media/image-") && file.mimeType.startsWith("image/"))
        }) { "備份附件與勾選紀錄不符" }
    }

    fun PostArchive.validateThread() {
        if (entries.isEmpty()) {
            require(!threadInterrupted) { "備份缺少串文內容" }
            return
        }
        val identifier = Regex("[A-Za-z0-9_-]+")
        val seen = mutableSetOf<String>()
        require(entries.first().sourceUrl == sourceUrl && entries.first().author == author &&
            entries.threadText() == text &&
            entries.sumOf { it.mediaCount.toLong() } == mainMedia.size.toLong() &&
            entries.firstNotNullOfOrNull { it.articleTitle } == article?.title) { "備份的串文內容與清單不符" }
        for ((index, entry) in entries.withIndex()) {
            require(entry.mediaCount >= 0 && identifier.matches(entry.id) &&
                (entry.replyTo == null || identifier.matches(entry.replyTo)) &&
                (index == 0 || entry.replyTo in seen) && seen.add(entry.id)) { "備份的串文順序無效" }
            require(listOfNotNull(entry.sourceUrl, entry.quote?.sourceUrl).all(::isWebLink)) { "備份的串文來源無效" }
            try {
                entry.publishedAt?.postDateLabel()
                entry.quote?.publishedAt?.postDateLabel()
            } catch (error: DateTimeException) {
                throw IllegalArgumentException("備份的串文時間無效", error)
            }
        }
    }

    private suspend fun restoreImages(directory: File, images: List<PostArchiveMedia>) {
        val context = currentCoroutineContext()
        val buffer = ByteArray(64 * 1024)
        File(directory, MARKDOWN_NAME).bufferedReader().use { reader ->
            for ((index, image) in images.withIndex()) {
                val prefix = PostArchiveMarkdown.imagePrefix(image, index + 1)
                while (true) {
                    context.ensureActive()
                    reader.mark(prefix.length)
                    if (prefix.all { reader.read() == it.code }) break
                    reader.reset()
                    var next = reader.read()
                    while (next != -1 && next != '\n'.code) next = reader.read()
                    require(next != -1) { "貼文缺少圖片 ${image.relativePath}" }
                }
                val encoded = object : InputStream() {
                    var closedImage = false
                    override fun read(): Int {
                        if (closedImage) return -1
                        val byte = reader.read()
                        require(byte in 0..127) { "貼文圖片資料無效" }
                        closedImage = byte == ')'.code
                        return if (closedImage) -1 else byte
                    }
                }
                val file = File(directory, image.relativePath)
                val decoded = Base64.getDecoder().wrap(encoded)
                file.outputStream().use { output ->
                    while (true) {
                        context.ensureActive()
                        val count = decoded.read(buffer)
                        if (count < 0) break
                        output.write(buffer, 0, count)
                    }
                }
                require(file.length() > 0 && (encoded.closedImage || reader.read() == ')'.code)) {
                    "無法還原圖片 ${image.relativePath}"
                }
            }
        }
    }

    private suspend fun InputStream.copyAndHash(output: OutputStream, size: Long): String {
        val context = currentCoroutineContext()
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(64 * 1024)
        var remaining = size
        while (true) {
            context.ensureActive()
            val count = read(buffer)
            if (count < 0) break
            remaining -= count
            if (remaining < 0) throw IOException("備份檔案大小異常")
            output.write(buffer, 0, count)
            digest.update(buffer, 0, count)
        }
        if (remaining != 0L) throw IOException("備份檔案不完整")
        return Base64.getEncoder().encodeToString(digest.digest())
    }
}

internal suspend fun <T> withPostZip(
    input: InputStream,
    cache: File,
    action: suspend (PostArchiveZip.Import) -> T,
): T {
    val source = File.createTempFile("post-import-", ".zip", cache)
    try {
        val context = currentCoroutineContext()
        source.outputStream().use { output ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                context.ensureActive()
                val count = input.read(buffer)
                if (count < 0) break
                output.write(buffer, 0, count)
            }
        }
        return ZipFile(source).use { zip ->
            if (zip.getEntry(METADATA_NAME) != null) return@use action(PostArchiveZip.openBackup(zip))
            val staged = Files.createTempDirectory(cache.toPath(), "post-share-").toFile()
            try {
                action(PostArchiveZip.openShare(zip, staged))
            } finally {
                staged.deleteRecursively()
            }
        }
    } finally {
        Files.deleteIfExists(source.toPath())
    }
}
