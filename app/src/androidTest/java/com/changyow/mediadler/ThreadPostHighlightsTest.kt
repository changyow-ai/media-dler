package com.changyow.mediadler

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import androidx.activity.compose.setContent
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.changyow.mediadler.core.model.ApiProfile
import com.changyow.mediadler.core.model.ApiProvider
import com.changyow.mediadler.core.model.PostAiConfig
import com.changyow.mediadler.data.post.PostEntry
import com.changyow.mediadler.data.post.threadPost
import com.changyow.mediadler.ui.picker.PostHighlightsDialog
import com.changyow.mediadler.ui.theme.MediaDlerTheme
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ThreadPostHighlightsTest {
    @Test fun repeatedPassagesOpenTheirOwnPostAndStopAtTheLastReadableEntry() = runBlocking<Unit> {
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposablePostFixture") == "true")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val profile = ApiProfile("chosen", "測試", ApiProvider.OPENAI, "https://example.invalid", "fixture")
        val config = PostAiConfig(profile.id, "fixture-model", "medium")
        val entries = listOf(
            PostEntry("101", "https://x.com/i/status/101", "Depart at six.", "@sample"),
            PostEntry("102", "https://x.com/i/status/102", "Schedule\nDepart at six.", "@sample", replyTo = "101"),
            PostEntry("103", "https://x.com/i/status/103", "Depart at six.", "@sample", replyTo = "102"),
        )
        val inputs = CopyOnWriteArrayList<String>()
        for (interrupted in listOf(false, true)) {
            val post = threadPost(if (interrupted) entries.take(2) else entries, interrupted)
            val target = if (interrupted) entries[1] else entries[2]
            val opened = CompletableDeferred<String?>()
            val monitor = object : Instrumentation.ActivityMonitor() {
                override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult? {
                    if (intent.action != Intent.ACTION_VIEW) return null
                    opened.complete(intent.dataString)
                    return Instrumentation.ActivityResult(Activity.RESULT_OK, null)
                }
            }
            instrumentation.addMonitor(monitor)
            try {
                ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                    scenario.onActivity { activity ->
                        activity.setContent {
                            MediaDlerTheme {
                                PostHighlightsDialog(post, profile, config, generate = { _, _, input, _ ->
                                    inputs.add(input)
                                    """[{"title":"六點發車。","paragraphs":[3,1]},{"title":"六點發車","paragraphs":[4]}]"""
                                }, close = {})
                            }
                        }
                    }
                    if (interrupted) postNode("串文讀取中斷，最後讀到第 2 則")
                    clickPostNode("送出")
                    postNode("六點發車。")
                    postNode("主貼 · 第 1 段")
                    postNode("第 2 則 · 第 2 段")
                    if (interrupted) postNode("串文讀取中斷，最後讀到第 2 則")
                    clickPostNode(if (interrupted) "第 2 則 · 第 2 段" else "第 3 則 · 第 1 段")
                    postNode("Depart at six.")
                    captureCollection(if (interrupted) "thread-cutoff" else "thread-citation")
                    clickPostNode(checkNotNull(target.sourceUrl))
                    assertEquals(target.sourceUrl, withTimeout(5_000) { opened.await() })
                }
            } finally {
                instrumentation.removeMonitor(monitor)
            }
        }
        assertEquals(listOf(
            """{"1":"Depart at six.","2":"Schedule","3":"Depart at six.","4":"Depart at six."}""",
            """{"1":"Depart at six.","2":"Schedule","3":"Depart at six."}""",
        ), inputs)
    }
}
