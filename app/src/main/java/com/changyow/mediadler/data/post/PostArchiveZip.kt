package com.changyow.mediadler.data.post

import com.changyow.mediadler.data.post.PostArchiveStore.Companion.MARKDOWN_NAME
import com.changyow.mediadler.data.post.PostArchiveStore.Companion.MEDIA_PATH
import com.changyow.mediadler.data.post.PostArchiveStore.Companion.METADATA_NAME
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.time.DateTimeException
import java.util.Base64
import java.util.UUID
import java.util.zip.CRC32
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
    private const val VERSION = 1
    private const val MAX_MANIFEST_BYTES = 16 * 1024 * 1024

    @Serializable
    private data class Manifest(val version: Int, val archive: PostArchive, val sha256: Map<String, String>)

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
        ZipOutputStream(output.buffered()).use { zip ->
            val hashes = linkedMapOf<String, String>()
            for (path in archive.paths()) {
                val file = File(directory, path)
                check(file.isFile && file.length() > 0) { "找不到備份檔案 $path" }
                if (path.startsWith("media/")) zip.setLevel(Deflater.NO_COMPRESSION)
                zip.putNextEntry(ZipEntry(path))
                hashes[path] = file.inputStream().use { it.copyAndHash(zip, file.length()) }
                zip.closeEntry()
            }
            zip.setLevel(Deflater.DEFAULT_COMPRESSION)
            zip.putNextEntry(ZipEntry(METADATA_NAME))
            val metadata = Json.encodeToString(Manifest(VERSION, archive, hashes)).toByteArray()
            check(metadata.size <= MAX_MANIFEST_BYTES) { "貼文備份清單過大" }
            zip.write(metadata)
            zip.closeEntry()
        }
    }

    suspend fun restore(input: InputStream, directory: File): PostArchive {
        val source = File(directory, ".import.zip")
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
        val verified = ZipFile(source).use { zip ->
            val entry = requireNotNull(zip.getEntry(METADATA_NAME)) { "缺少 archive.json，請選擇含備份清單的貼文 ZIP" }
            require(entry.size in 1L..MAX_MANIFEST_BYTES.toLong()) { "備份清單大小異常" }
            val bytes = ByteArray(entry.size.toInt())
            zip.getInputStream(entry).use { stream ->
                DataInputStream(stream).readFully(bytes)
                require(stream.read() == -1 && CRC32().apply { update(bytes) }.value == entry.crc) { "備份清單損壞" }
            }
            val manifest = Json.decodeFromString<Manifest>(bytes.decodeToString(throwOnInvalidSequence = true))
            require(manifest.version == VERSION) { "不支援這個 ZIP 備份版本" }
            val post = manifest.archive.forExport()
            require(post.id.length == 36 && UUID.fromString(post.id).toString() == post.id && isWebLink(post.sourceUrl)) { "貼文識別碼或來源無效" }
            post.validateThread()
            val media = post.media.associateBy { it.relativePath }
            require(media.size == post.media.size && media.all { (path, item) ->
                MEDIA_PATH.matches(path) && if (item.isVideo) {
                    path.startsWith("media/video-") && path.endsWith(".mp4") && item.mimeType == "video/mp4"
                } else {
                    path.startsWith("media/image-") && item.mimeType.startsWith("image/")
                }
            } && post.article?.mediaPaths.orEmpty().all { media[it]?.isVideo == true }) { "備份附件清單無效" }
            val filesBySlot = post.attachments.mapNotNull { it.file }
            require(filesBySlot.distinctBy { it.relativePath }.size == filesBySlot.size && post.attachments.all { slot ->
                val file = slot.file ?: return@all true
                val path = file.relativePath
                slot.selected && file.isVideo == (slot.kind == PostMediaKind.VIDEO) &&
                    (media[path] == file || post.article != null && path !in media && MEDIA_PATH.matches(path) &&
                        path.startsWith("media/image-") && file.mimeType.startsWith("image/"))
            }) { "備份附件與勾選紀錄不符" }
            val paths = post.paths()
            require(manifest.sha256.keys == paths.toSet()) { "檔案清單與貼文不符" }
            val files = paths.map { path ->
                requireNotNull(zip.getEntry(path)) { "備份缺少 $path" }
            }
            require(zip.size() == files.size + 1) { "ZIP 含有重複或非貼文檔案" }
            var available = directory.usableSpace
            if (media.isNotEmpty() || filesBySlot.isNotEmpty()) check(File(directory, "media").mkdir()) { "無法建立附件資料夾" }
            for (file in files) {
                context.ensureActive()
                require(file.size > 0L) { "檔案內容不完整 ${file.name}" }
                require(file.size <= available) { "儲存空間不足，無法還原貼文" }
                available -= file.size
                val hash = zip.getInputStream(file).use { stream ->
                    File(directory, file.name).outputStream().use { stream.copyAndHash(it, file.size) }
                }
                require(hash == manifest.sha256[file.name]) { "檔案校驗失敗 ${file.name}" }
            }
            manifest
        }
        check(source.delete()) { "無法移除匯入暫存檔" }
        val archive = verified.archive.forExport()
        val images = archive.mainMedia.filterNot(PostArchiveMedia::isVideo)
        if (images.isNotEmpty()) restoreImages(directory, images)
        if (archive.entries.isNotEmpty()) {
            val digest = MessageDigest.getInstance("SHA-256")
            PostArchiveMarkdown.write(archive, directory, object : OutputStream() {
                override fun write(value: Int) = digest.update(value.toByte())
                override fun write(bytes: ByteArray, offset: Int, count: Int) = digest.update(bytes, offset, count)
            })
            require(Base64.getEncoder().encodeToString(digest.digest()) == verified.sha256[MARKDOWN_NAME]) {
                "串文內容或附件位置與 Markdown 不符"
            }
        }
        return archive
    }

    private fun PostArchive.validateThread() {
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
