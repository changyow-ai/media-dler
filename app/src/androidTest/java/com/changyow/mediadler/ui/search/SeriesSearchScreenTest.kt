package com.changyow.mediadler.ui.search

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.material3.Surface
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import com.changyow.mediadler.MainActivity
import com.changyow.mediadler.ShareReceiverActivity
import com.changyow.mediadler.awaitPostNode
import com.changyow.mediadler.captureCollection
import com.changyow.mediadler.clickPostNode
import com.changyow.mediadler.core.extract.SiteId
import com.changyow.mediadler.core.model.SearchItem
import com.changyow.mediadler.core.model.SearchPage
import com.changyow.mediadler.enterPostText
import com.changyow.mediadler.postNode
import com.changyow.mediadler.ui.theme.MediaDlerTheme
import com.changyow.mediadler.visiblePostNodes
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 29)
class SeriesSearchScreenTest {
    @Test fun siteLabelsLeaveBothCatalogsOpenForEpisodeSelection() = runBlocking<Unit> {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val results = listOf(
            SearchItem(SiteId.GIMY_TV, "1", "試驗", "https://gimytw.cc/voddetail2/1.html", progress = "HD"),
            SearchItem(SiteId.GIMY_TV, "2", "極速 Fastest", "https://gimytw.cc/voddetail2/2.html", progress = "無播放"),
        )
        val opened = Channel<String>(2)
        val monitor = object : Instrumentation.ActivityMonitor() {
            override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult? {
                if (intent.component?.className != ShareReceiverActivity::class.java.name) return null
                opened.trySend(checkNotNull(intent.getStringExtra(Intent.EXTRA_TEXT))).getOrThrow()
                return Instrumentation.ActivityResult(Activity.RESULT_OK, null)
            }
        }
        instrumentation.addMonitor(monitor)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { activity ->
                    activity.setContent {
                        MediaDlerTheme {
                            Surface {
                                SeriesSearchScreen { _, _, _ -> Result.success(SearchPage(results)) }
                            }
                        }
                    }
                }
                enterPostText("test")
                val search = instrumentation.awaitPostNode("搜尋按鈕") { node ->
                    node.text?.toString() == "搜尋" && generateSequence(node) { it.parent }.any { it.isEnabled && it.isClickable }
                }
                val button = generateSequence(search) { it.parent }.first { it.isEnabled && it.isClickable }
                check(button.performAction(AccessibilityNodeInfo.ACTION_CLICK))
                postNode("站方標示「HD」")
                postNode("站方標示「無播放」")
                captureCollection("search-results")
                scenario.onActivity {
                    assertEquals(2, visiblePostNodes().count { node ->
                        node.config.getOrNull(SemanticsProperties.Text)?.singleOrNull()?.text == "選集"
                    })
                }
                for (item in results) {
                    clickPostNode("選取《${item.title}》集數")
                    assertEquals(item.catalogUrl, withTimeout(5_000) { opened.receive() })
                }
            }
        } finally {
            instrumentation.removeMonitor(monitor)
        }
    }
}
