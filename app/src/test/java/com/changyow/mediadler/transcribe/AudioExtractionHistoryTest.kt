package com.changyow.mediadler.transcribe

import com.changyow.mediadler.core.repo.DownloadOutput
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest

class AudioExtractionHistoryTest {
    private val saved = Result.success(DownloadOutput("content://media/42", "club (1).m4a", "audio/mp4"))

    @Test fun historyWriteFailureKeepsTheSavedFilenameOrOriginalFailure() = runTest {
        val warning = AudioExtractionService.recordExtraction("club.mp4", saved) { throw IOException() }
        assertTrue("已儲存 club (1).m4a" in requireNotNull(warning))
        assertTrue("無法寫入下載紀錄" in warning)
        val failed = Result.failure<DownloadOutput>(IOException("空間不足"))
        val reason = AudioExtractionService.recordExtraction("club.mp4", failed) { throw IOException() }
        assertTrue("取出聲音失敗：空間不足" in requireNotNull(reason))
        assertTrue("無法寫入下載紀錄" in reason)
    }

    @Test fun onlyHistoryIoErrorsProduceWarnings() = runTest {
        assertNull(AudioExtractionService.recordExtraction("club.mp4", saved) {})
        assertFailsWith<CancellationException> {
            AudioExtractionService.recordExtraction("club.mp4", saved) { throw CancellationException() }
        }
        assertFailsWith<IllegalArgumentException> {
            AudioExtractionService.recordExtraction("club.mp4", saved) { throw IllegalArgumentException() }
        }
    }
}
