package com.changyow.mediadler.ui.picker

import android.net.Uri
import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.compose.material3.Surface
import androidx.compose.runtime.key
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.state.ToggleableState
import androidx.core.view.allViews
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import com.changyow.mediadler.MainActivity
import com.changyow.mediadler.core.model.DownloadRequest
import com.changyow.mediadler.core.model.FormatSelection
import com.changyow.mediadler.core.model.MediaItem
import com.changyow.mediadler.core.model.VideoPart
import com.changyow.mediadler.data.ytdlp.createVideoFixture
import com.changyow.mediadler.ui.common.PreviewVideoView
import com.changyow.mediadler.ui.theme.MediaDlerTheme
import java.io.File
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Test

class SplitPickerDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    @Test fun perVideoOnly() = runBlocking {
        ActivityScenario.launch(MainActivity::class.java).use { scene ->
            for ((index, length) in listOf(7200L, null, 3600L, null, 7200L).withIndex()) {
                val selection = if (index == 3) FormatSelection.ImageOriginal else if (index == 4)
                    FormatSelection.Audio(com.changyow.mediadler.core.model.AudioFormat.MP3) else FormatSelection.BestVideo
                val item = MediaItem("https://example.org/video", null, "fixture", "海岸風景", null, length,
                    index == 3, emptyList())
                var request: DownloadRequest? = null
                scene.onActivity { activity ->
                    activity.setContent {
                        MediaDlerTheme {
                            Surface {
                                key(index) {
                                    PickerContent(PickerViewModel.UiState.Picker(listOf(item), listOf(selection)),
                                        { request = it.single() }, {}, {})
                                }
                            }
                        }
                    }
                }
                fun nodes(activity: MainActivity) = activity.window.decorView.allViews.filterIsInstance<ViewRootForTest>()
                    .flatMap { it.semanticsOwner.getAllSemanticsNodes(mergingEnabled = true).asSequence() }
                    .filter { !it.boundsInWindow.isEmpty }.associateBy({ it.config.getOrNull(SemanticsProperties.Text)?.joinToString { it.text } }, { it.config })
                withTimeout(10000L) {
                    var ready = false
                    while (!ready) {
                        delay(100)
                        scene.onActivity { ready = it.hasWindowFocus() && nodes(it).keys.any { key -> key == "下載（1）" } }
                    }
                }
                instrumentation.waitForIdleSync()
                scene.onActivity {
                    val list = nodes(it)
                    val choice = list.entries.singleOrNull { entry -> entry.key?.startsWith("分檔儲存") == true }
                    check((choice != null) == (index < 3)) { "choice $index ${list.keys}" }
                    check(list.keys.any { text -> text?.contains("建議分檔") == true } == (index == 0)) { "hint $index ${list.keys}" }
                    if (choice != null) check(choice.value[SemanticsProperties.ToggleableState] == ToggleableState.Off)
                }
                if (index == 0) {
                    instrumentation.sendStatus(0, Bundle().apply { putString("stream", "SPLIT_HINT_VISIBLE\n") })
                    delay(2500)
                }
                if (index < 2) {
                    scene.onActivity {
                        val split = nodes(it).entries.single { entry -> entry.key?.startsWith("分檔儲存") == true }.value
                        check(split[SemanticsActions.OnClick].action!!())
                    }
                    delay(250)
                }
                scene.onActivity {
                    val list = nodes(it)
                    check(list.keys.none { key -> key?.contains("建議分檔") == true })
                    check(list.getValue("下載（1）")[SemanticsActions.OnClick].action!!())
                    check(request?.splitVideo == (index < 2))
                }
                instrumentation.sendStatus(0, Bundle().apply { putString("stream", "PICKER duration=$length selection=$selection split=${request?.splitVideo}\n") })
            }
        }
    }

    @Test fun crossFilePlayback() = runBlocking<Unit> {
        val file = File.createTempFile("split-player", ".mp4", instrumentation.targetContext.cacheDir)
        try {
            check(file.delete())
            createVideoFixture(file, 4)
            val uri = Uri.fromFile(file)
            val next = File(file.parentFile, "next-${file.name}")
            file.copyTo(next)
            val parts = listOf(VideoPart(uri.toString(), 4000), VideoPart(Uri.fromFile(next).toString(), 4000))
            ActivityScenario.launch(MainActivity::class.java).use { scene ->
                lateinit var player: PreviewVideoView
                var duration = 0
                var playing = false
                var failed = false
                scene.onActivity { activity ->
                    player = PreviewVideoView(activity, Uri.EMPTY, parts, { true }, {}, { duration = it }, {}, { playing = it }, { failed = true })
                    activity.setContentView(player)
                }
                suspend fun awaitState(predicate: () -> Boolean) {
                    withTimeout(12000L) {
                        var ready = false
                        while (!ready) {
                            delay(80)
                            scene.onActivity { check(!failed); ready = predicate() }
                        }
                    }
                }
                awaitState { playing && duration == 8000 && player.position > 0 }
                scene.onActivity { player.pause(); player.seek(5500) }
                delay(600)
                awaitState { !playing && player.position in 5000..6000 }
                scene.onActivity { player.seek(2800); player.play() }
                awaitState { playing && player.position in 2500..3900 }
                awaitState { playing && player.position > 4400 }
                awaitState { !playing && player.position == duration }
                scene.onActivity { player.play() }
                awaitState { playing && player.position in 1..2200 }
                scene.onActivity { player.release() }
            }
        } finally {
            File(file.parentFile, "next-${file.name}").delete()
            file.delete()
        }
    }
}
