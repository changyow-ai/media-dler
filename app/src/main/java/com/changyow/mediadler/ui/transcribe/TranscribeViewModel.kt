package com.changyow.mediadler.ui.transcribe

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.changyow.mediadler.core.model.ApiProfile
import com.changyow.mediadler.core.model.PostAiConfig
import com.changyow.mediadler.data.api.ApiClient
import com.changyow.mediadler.transcribe.TranscriptJob
import com.changyow.mediadler.transcribe.TranscriptStatus
import com.changyow.mediadler.transcribe.TranscriptionManager
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal sealed interface SummaryState {
    data object Loading : SummaryState
    data class Ready(val points: List<VideoHighlight>) : SummaryState
    data class Failed(val reason: String) : SummaryState
}

internal class TranscribeViewModel(
    private val manager: TranscriptionManager,
    private val jobId: String,
) : ViewModel() {

    val job: StateFlow<TranscriptJob?> = manager.jobs
        .map { list -> list.firstOrNull { it.id == jobId } }
        .onEach { j ->
            // Mark the result as seen once the user is looking at the finished page.
            if (j?.status == TranscriptStatus.COMPLETED && !j.seen) manager.markSeen(jobId)
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), manager.job(jobId))

    fun cancel() = manager.cancel(jobId)

    var summary by mutableStateOf<SummaryState?>(null)
        private set
    private var request: Job? = null

    fun summarize(profile: ApiProfile, config: PostAiConfig) {
        if (summary == SummaryState.Loading) return
        val transcript = requireNotNull(job.value)
        summary = SummaryState.Loading
        request = viewModelScope.launch {
            summary = try {
                val points = withContext(Dispatchers.Default) {
                    videoHighlights(transcript) { input, instructions ->
                        ApiClient.generateText(profile, config, input, instructions)
                    }
                }
                SummaryState.Ready(points)
            } catch (error: IOException) {
                SummaryState.Failed(error.message ?: "無法整理重點")
            }
        }
    }

    fun cancelSummary() {
        request?.cancel()
        summary = null
    }
}
