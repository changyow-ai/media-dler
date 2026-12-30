package com.changyow.mediadler.ui.picker

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.changyow.mediadler.core.download.SelectionPlanner
import com.changyow.mediadler.core.extract.PlaybackPage
import com.changyow.mediadler.core.extract.SpecialSources
import com.changyow.mediadler.core.model.DownloadRequest
import com.changyow.mediadler.core.model.FormatSelection
import com.changyow.mediadler.core.model.MediaItem
import com.changyow.mediadler.core.model.QueuedSpec
import com.changyow.mediadler.core.model.ShareMode
import com.changyow.mediadler.core.repo.MediaExtractor
import com.changyow.mediadler.core.repo.SettingsRepository
import com.changyow.mediadler.data.web.SitePageClient
import com.changyow.mediadler.download.DownloadQueue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

class PickerViewModel(
    private val url: String,
    private val extractor: MediaExtractor,
    private val settings: SettingsRepository,
    private val queue: DownloadQueue,
    private val forcePicker: Boolean = false,
) : ViewModel() {

    sealed interface UiState {
        sealed interface Loading : UiState
        data object Preparing : Loading
        class Resolving : Loading {
            val started = TimeSource.Monotonic.markNow()
        }
        data object Queuing : Loading
        data class Verification(val page: PlaybackPage) : UiState
        data class Error(val message: String) : UiState
        data class Picker(val items: List<MediaItem>, val defaultSelections: List<FormatSelection>) : UiState
        data class Submitted(val count: Int) : UiState
    }

    private val _state = MutableStateFlow<UiState>(UiState.Preparing)
    private val submitLock = Any()
    private var submitting = false
    val state: StateFlow<UiState> = _state.asStateFlow()

    init {
        load()
    }

    fun verified(item: MediaItem) {
        val verification = _state.value as? UiState.Verification ?: return
        require(verification.page.matches(item.source.pageUrl))
        load(item.copy(source = item.source.copy(originalUrl = url)))
    }

    fun retry() {
        if (_state.value is UiState.Error) load()
    }

    private fun load(verified: MediaItem? = null) {
        _state.value = UiState.Preparing
        viewModelScope.launch {
            try {
                val current = settings.settings.first()
                val oneTap = !forcePicker && current.shareMode == ShareMode.ONE_TAP
                val episode = SpecialSources.episodePageOrNull(url)
                val pending = when {
                    !forcePicker && episode != null -> QueuedSpec.Page(episode,
                        current.defaultVideoQuality.maxHeight?.let { FormatSelection.CappedVideo(it) } ?: FormatSelection.BestVideo)
                    oneTap && verified == null && PlaybackPage.from(url) != null ->
                        QueuedSpec.Playback(url, SelectionPlanner.defaultVideoSelection(current))
                    else -> null
                }
                if (pending != null) {
                    _state.value = UiState.Queuing
                    val ids = withContext(Dispatchers.IO) {
                        queue.submitBatch(listOf(pending), adRemovalPolicy = current.adRemovalPolicy)
                    }
                    _state.value = UiState.Submitted(ids.size)
                    return@launch
                }
                val items = if (verified != null) listOf(verified) else {
                    _state.value = UiState.Resolving()
                    val extraction = viewModelScope.async { extractor.extract(url) }
                    val result = withTimeoutOrNull(90.seconds) { extraction.await() }
                    if (result == null) {
                        extraction.cancel()
                        _state.value = UiState.Error("解析逾時，請確認網路連線後重試。")
                        return@launch
                    }
                    result.getOrThrow()
                }
                when {
                    items.isEmpty() -> _state.value = UiState.Error("找不到可下載的媒體")
                    oneTap && (items.size == 1 || current.downloadAllWhenMultiple) -> {
                        _state.value = UiState.Queuing
                        val ids = withContext(Dispatchers.IO) {
                            queue.submitRequests(items.map { DownloadRequest(it, SelectionPlanner.defaultSelection(it, current)) },
                                adRemovalPolicy = current.adRemovalPolicy)
                        }
                        _state.value = UiState.Submitted(ids.size)
                    }
                    else -> _state.value = UiState.Picker(items, items.map { SelectionPlanner.defaultSelection(it, current) })
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: SitePageClient.VerificationRequired) {
                _state.value = PlaybackPage.from(url)?.let { UiState.Verification(it) } ?: UiState.Error(requireNotNull(error.message))
            } catch (error: Exception) {
                _state.value = UiState.Error(error.message ?: "解析或保存任務失敗")
            }
        }
    }

    fun submit(requests: List<DownloadRequest>) {
        if (requests.isEmpty()) return
        synchronized(submitLock) {
            if (submitting || _state.value !is UiState.Picker) return
            submitting = true
        }
        viewModelScope.launch {
            try {
                val policy = settings.settings.first().adRemovalPolicy
                val ids = withContext(Dispatchers.IO) {
                    queue.submitRequests(requests, allowPageDuplicates = forcePicker, adRemovalPolicy = policy)
                }
                _state.value = UiState.Submitted(ids.size)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                _state.value = UiState.Error(error.message ?: "無法保存下載任務")
            } finally {
                synchronized(submitLock) { submitting = false }
            }
        }
    }
}
