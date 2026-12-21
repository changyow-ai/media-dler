package com.changyow.mediadler.data.post

import android.net.Uri
import android.provider.DocumentsContract
import android.system.ErrnoException
import android.system.Os
import com.changyow.mediadler.transcribe.TranscriptJob
import com.changyow.mediadler.transcribe.TranscriptStatus

internal fun List<TranscriptJob>.completedTranscript(
    uri: Uri,
    sourceUrl: String?,
    uniqueVideo: Boolean,
    fingerprint: String? = null,
    publishedUri: Uri? = null,
): TranscriptJob? = PostVideoTranscripts(this).find(uri, sourceUrl, uniqueVideo, fingerprint, publishedUri, uri.videoFileKey())

internal data class VideoFileKey(val device: Long, val inode: Long)

internal fun Uri.videoFileKey(): VideoFileKey? {
    if (scheme != "file") return null
    val localPath = path ?: return null
    return try {
        val info = Os.stat(localPath)
        VideoFileKey(info.st_dev, info.st_ino)
    } catch (_: ErrnoException) {
        null
    }
}

internal class PostVideoTranscripts(jobs: List<TranscriptJob>) {
    private val videos = mutableMapOf<String, TranscriptJob>()
    private val files = mutableMapOf<VideoFileKey, TranscriptJob>()
    private val sources = mutableMapOf<String, TranscriptJob>()

    init {
        for (job in jobs) {
            if (job.status != TranscriptStatus.COMPLETED || job.text.isBlank()) continue
            val source = job.mediaUri
            videos.putIfAbsent(source, job)
            Uri.parse(source).videoFileKey()?.let { files.putIfAbsent(it, job) }
            if (job.isUrl) {
                sources.putIfAbsent(postSourceKey(source), job)
                if (SocialPostPlatform.fromUrl(source) == null) {
                    videos.putIfAbsent("video:" + videoFingerprint(source), job)
                }
            } else if (job.originalUri == null && source.endsWith("/transcribe/input/${job.id}")) {
                videos.putIfAbsent(job.id, job)
            }
        }
    }

    fun find(
        uri: Uri,
        sourceUrl: String?,
        uniqueVideo: Boolean,
        fingerprint: String?,
        publishedUri: Uri?,
        fileKey: VideoFileKey?,
    ): TranscriptJob? {
        val source = sourceUrl?.let(::postSourceKey)
        for (location in listOfNotNull(uri, publishedUri)) {
            val key = location.toString()
            if (!uniqueVideo && source != null && location.scheme in setOf("http", "https") && postSourceKey(key) == source) continue
            videos[key]?.let { return it }
            if (location.scheme == "content" || location.scheme == "file") {
                videos[TranscriptJob.idFor(key)]?.let { return it }
                if (DocumentsContract.isTreeUri(location) && location.pathSegments.getOrNull(2) == "document") {
                    val document = DocumentsContract.buildDocumentUri(location.authority, DocumentsContract.getDocumentId(location))
                    videos[document.toString()]?.let { return it }
                    videos[TranscriptJob.idFor(document.toString())]?.let { return it }
                }
            }
        }
        if (fileKey != null) files[fileKey]?.let { return it }
        if (fingerprint != null) videos["video:$fingerprint"]?.let { return it }
        return if (uniqueVideo && source != null) sources[source] else null
    }
}
