package com.changyow.mediadler.ui.home

import com.changyow.mediadler.core.model.DownloadStatus
import com.changyow.mediadler.core.model.DownloadTask
import com.changyow.mediadler.util.MimeTypes

internal enum class DownloadContent(val label: String) {
    ALL("全部"), VIDEO("影片"), IMAGE("圖片"), AUDIO("音訊");

    fun includes(task: DownloadTask): Boolean = this == ALL || this == task.contentType
}

internal val DownloadTask.contentType: DownloadContent
    get() {
        if (videoParts.isNotEmpty()) return DownloadContent.VIDEO
        return mimeType.category() ?: outputUri?.substringBefore('?')?.substringAfterLast('/')
            ?.substringAfterLast('.', "")?.let(MimeTypes::fromExtension).category() ?: when {
            formatLabel.equals("Image", ignoreCase = true) -> DownloadContent.IMAGE
            formatLabel.equals("MP3", ignoreCase = true) || formatLabel.equals("M4A", ignoreCase = true) -> DownloadContent.AUDIO
            else -> DownloadContent.VIDEO
        }
    }

private fun String?.category(): DownloadContent? = when (this?.substringBefore('/')?.lowercase()) {
    "video" -> DownloadContent.VIDEO
    "image" -> DownloadContent.IMAGE
    "audio" -> DownloadContent.AUDIO
    else -> null
}

internal val DownloadTask.hasDownloadedFile: Boolean
    get() = status == DownloadStatus.COMPLETED && !outputUri.isNullOrBlank()

internal val DownloadTask.isAudioExtraction: Boolean
    get() = sourceUrl.isEmpty() && contentType == DownloadContent.AUDIO
