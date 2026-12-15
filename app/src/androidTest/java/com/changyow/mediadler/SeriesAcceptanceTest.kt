package com.changyow.mediadler

import android.os.Bundle
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsConfiguration
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import androidx.core.view.allViews
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.changyow.mediadler.core.model.DownloadStatus
import com.changyow.mediadler.core.model.isActive
import com.changyow.mediadler.download.DownloadRunner.Phase
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Base64

@RunWith(AndroidJUnit4::class)
class SeriesAcceptanceTest {
    private val args = InstrumentationRegistry.getArguments()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    @Test
    fun enterKeyword() {
        assumeTrue(args.containsKey("keyword64"))
        val keyword = Base64.getDecoder().decode(args.getString("keyword64")).decodeToString(throwOnInvalidSequence = true)
        require(keyword.length in 1..256 && keyword.none(Char::isISOControl))
        val seconds = args.getString("holdSeconds", "300").toLong()
        require(seconds in 1..600)
        val app = instrumentation.targetContext.appContainer
        val queue = app.downloadQueue
        check(!queue.hasQueued() && queue.activeCount() == 0)
        val originalIds = queue.tasks.value.map { it.id }.toSet()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.awaitNode("搜尋 tab", {
                it.contains(SemanticsProperties.Selected) &&
                    it.getOrNull(SemanticsProperties.Text)?.singleOrNull()?.text == "搜尋"
            }) {
                check(!it[SemanticsProperties.Selected])
                check(it[SemanticsActions.OnClick].action!!())
            }
            val field = { config: SemanticsConfiguration ->
                config.contains(SemanticsActions.SetText) &&
                    config.getOrNull(SemanticsProperties.ContentDescription)?.contains("片名") == true
            }
            scenario.awaitNode("片名", field) {
                check(it[SemanticsProperties.EditableText].isEmpty())
                check(it[SemanticsActions.OnClick].action!!())
            }
            scenario.awaitNode("片名 focus", { field(it) && it[SemanticsProperties.Focused] }) {
                check(it[SemanticsActions.SetText].action!!(AnnotatedString(keyword)))
            }
            scenario.awaitNode("片名 readback", { field(it) && it[SemanticsProperties.EditableText].text == keyword }) {
                val actual = it[SemanticsProperties.EditableText].text
                val encoded = Base64.getEncoder().encodeToString(actual.toByteArray())
                instrumentation.sendStatus(0, Bundle().apply {
                    putString("stream", "QA_SEARCH_READY keyword64=$encoded holdSeconds=$seconds\n")
                })
            }
            runBlocking {
                delay(seconds * 1000)
                queue.tasks.combine(app.downloadRunner.state) { tasks, runner ->
                    tasks.none { it.status.isActive } && (runner.phase == Phase.PAUSED ||
                        runner.phase == Phase.IDLE && tasks.none { it.status == DownloadStatus.QUEUED })
                }.first { it }
            }
            for (task in queue.tasks.value.filter { it.id !in originalIds }) {
                instrumentation.sendStatus(0, Bundle().apply {
                    putString("stream", "QA_SEARCH_TASK id=${task.id} status=${task.status}\n")
                })
            }
        }
    }

    private fun ActivityScenario<MainActivity>.awaitNode(
        label: String,
        matches: (SemanticsConfiguration) -> Boolean,
        action: (SemanticsConfiguration) -> Unit,
    ) = runBlocking {
        var found = false
        withTimeoutOrNull(15_000) {
            while (!found) {
                onActivity { activity ->
                    if (!activity.hasWindowFocus()) return@onActivity
                    val root = activity.window.decorView.allViews.filterIsInstance<ViewRootForTest>().singleOrNull()
                        ?: return@onActivity
                    if (root.hasPendingMeasureOrLayout) return@onActivity
                    val nodes = root.semanticsOwner.getAllSemanticsNodes(mergingEnabled = true).filter {
                        !it.boundsInWindow.isEmpty && matches(it.config)
                    }
                    check(nodes.size <= 1) { "Multiple matches for $label" }
                    nodes.singleOrNull()?.let {
                        action(it.config)
                        found = true
                    }
                }
                if (!found) delay(50)
            }
        }
        check(found) { "Timed out waiting for $label" }
    }
}
