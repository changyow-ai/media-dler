package com.changyow.mediadler.data.ytdlp

import com.changyow.mediadler.core.extract.ThreadsUrl
import com.changyow.mediadler.core.extract.YtDlpInfoParser
import com.changyow.mediadler.core.model.MediaItem
import com.changyow.mediadler.core.repo.MediaExtractor
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext

class YtDlpMediaExtractor(
    private val engine: EngineInitializer,
) : MediaExtractor {

    override suspend fun extract(url: String): Result<List<MediaItem>> = withEngine(url) {
        val target = ThreadsUrl.embedUrlOrNull(url) ?: url
        val items = YtDlpInfoParser.parse(fetchInfo(target), target, originalUrl = url)
        check(items.isNotEmpty()) { "找不到可下載的媒體（可能不支援此網站或需要登入）" }
        // yt-dlp's html5 extractor names Threads media generically ("Threads (1)").
        val code = ThreadsUrl.postCode(url) ?: return@withEngine items
        items.mapIndexed { index, item ->
            val suffix = if (items.size > 1) "_${index + 1}" else ""
            item.copy(title = "ThreadsVideo_$code$suffix")
        }
    }

    internal suspend fun extractInfo(url: String): Result<String> = withEngine(url) {
        fetchInfo(url, allowMetadataOnly = true)
    }

    private suspend fun <T> withEngine(url: String, extract: suspend () -> T): Result<T> =
        withContext(Dispatchers.IO) {
            val state = engine.ensureInit()
            if (state is EngineState.Failed) {
                return@withContext Result.failure(IllegalStateException(state.message))
            }
            runCatching { extract() }
                .recoverCatching {
                    if (it is CancellationException) throw it
                    // Self-heal: a stale bundled yt-dlp commonly fails (esp. YouTube).
                    // Refresh the engine once and retry before giving up.
                    engine.update()
                    extract()
                }
                .recoverCatching {
                    if (it is CancellationException) throw it
                    throw IllegalStateException("${it.message}\n\n來源：$url", it)
                }
        }

    private suspend fun fetchInfo(target: String, allowMetadataOnly: Boolean = false): String {
        val request = YoutubeDLRequest(target).apply {
            addOption("-J")
            addOption("--no-warnings")
            addOption("--playlist-items", "1:50")
            // Instagram exposes photos as thumbnails with no video formats. Keep those
            // entries (including photos in mixed carousels) for YtDlpInfoParser.
            if (allowMetadataOnly || INSTAGRAM_URL.containsMatchIn(target)) {
                addOption("--ignore-no-formats-error")
            }
        }
        return runInterruptible { engine.execute(request).out }
    }

    private companion object {
        val INSTAGRAM_URL = Regex("""^https?://(?:www\.)?instagram\.com/""", RegexOption.IGNORE_CASE)
    }
}
