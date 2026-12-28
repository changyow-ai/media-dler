package com.changyow.mediadler.data.post

import android.content.Intent
import android.view.inspector.WindowInspector
import androidx.activity.compose.setContent
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.state.ToggleableState
import androidx.core.view.allViews
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import com.changyow.mediadler.MainActivity
import com.changyow.mediadler.PostMarkdownActivity
import com.changyow.mediadler.appContainer
import com.changyow.mediadler.core.model.VideoQuality
import com.changyow.mediadler.ui.picker.SocialPostShareSheet
import com.changyow.mediadler.ui.theme.MediaDlerTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 29)
class PostPreviewDeviceTest {
    private fun visibleNodes() = WindowInspector.getGlobalWindowViews().filter { it.hasWindowFocus() }
        .flatMap { it.allViews.filterIsInstance<ViewRootForTest>().toList() }
        .filterNot { it.hasPendingMeasureOrLayout }
        .flatMap { it.semanticsOwner.getAllSemanticsNodes(mergingEnabled = true) }
        .filterNot { it.boundsInWindow.isEmpty }

    @Test fun onlyLocalRemovalRetainsAnOpenableExternalRow() = runBlocking<Unit> {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposablePostFixture") == "true")
        val context = instrumentation.targetContext
        val container = context.appContainer
        val publisher = container.postArchivePublisher
        val store = container.postArchives
        check(store.list(refresh = true).isEmpty() && publisher.locations().isEmpty())
        val id = UUID.randomUUID().toString()
        val post = SocialPost("https://x.com/example/status/234", "Removal fixture",
            media = listOf(PostMedia("fixture:///absent", PostMediaKind.IMAGE)))
        val archive = store.save(post, "Fixture note", id)
        suspend fun find(label: String, click: Boolean = false, partial: Boolean = false) = withTimeoutOrNull(15_000L) {
            var found = false
            while (!found) {
                instrumentation.runOnMainSync {
                    val match = visibleNodes().singleOrNull { node ->
                        val text = node.config.getOrNull(SemanticsProperties.Text).orEmpty()
                        val description = node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
                        (text.any { it.text == label || partial && label in it.text } || label in description) &&
                            (!click || node.config.contains(SemanticsActions.OnClick))
                    } ?: return@runOnMainSync
                    if (click) check(match.config[SemanticsActions.OnClick].action!!.invoke())
                    found = true
                }
                if (!found) delay(80)
            }
        } ?: error("Missing unique UI element: $label")
        try {
            publisher.publish(archive)
            container.postEdits.save(id, PostMetadata(archive.note, "Fixture category"))
            val intent = Intent(context, MainActivity::class.java).putExtra(MainActivity.EXTRA_OPEN_POST_ARCHIVES, true)
            ActivityScenario.launch<MainActivity>(intent).use {
                find("補齊缺件")
                find("這則貼文的選項", click = true)
                find("刪除所有備份檔案")
                find("移除 App 內副本", click = true)
                find("外部 Markdown、圖片與影片都會保留", partial = true)
                find("移除後將無法補齊", partial = true)
                find("移除 App 內副本", click = true)
                find("僅外部", partial = true)
                check(store.load(id) == null)
            }
            ActivityScenario.launch<PostMarkdownActivity>(PostMarkdownActivity.publishedIntent(context, id)).use {
                find("Removal fixture")
                find("Fixture note")
                find("Fixture category")
            }
        } finally {
            publisher.locations()[id]?.markdownUri?.let(container.postEdits::forget)
            check(publisher.delete(id))
        }
    }

    @Test fun mixedPreviewPreservesSelectionOrder() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposablePostFixture") == "true")
        val first = PostMedia("fixture:///first.png", PostMediaKind.IMAGE)
        val video = PostMedia("fixture:///middle.mp4", PostMediaKind.VIDEO)
        val last = PostMedia("fixture:///last.png", PostMediaKind.IMAGE)
        val post = SocialPost("fixture:///carousel", "", media = listOf(first, video, last))
        val backup = CompletableDeferred<Pair<SocialPost, String?>>()
        ActivityScenario.launch(MainActivity::class.java).use { scene ->
            scene.onActivity { activity ->
                activity.setContent {
                    MediaDlerTheme {
                        SocialPostShareSheet(
                            platform = "X",
                            sharedUrl = post.sourceUrl,
                            loadQuality = { VideoQuality.BEST },
                            loadPost = { post },
                            onSaveLater = { _, _ -> error("Unexpected temporary save") },
                            onBackup = { preview, _, selection, _ ->
                                backup.complete(preview to selection)
                                null
                            },
                            onDownloadVideos = { _, _ -> error("Unexpected download") },
                            onDownload = {}, onTranscribe = {}, onClose = {},
                        )
                    }
                }
            }

            fun SemanticsNode.label() = config.getOrNull(SemanticsProperties.Text)?.singleOrNull()?.text
            suspend fun clickAfterSelection(firstState: ToggleableState, label: String) = withTimeout(15_000L) {
                var clicked = false
                while (!clicked) {
                    scene.onActivity {
                        val nodes = visibleNodes()
                        val rows = nodes.filter { it.config.contains(SemanticsProperties.ToggleableState) }
                            .sortedBy { it.boundsInWindow.top }
                        if (rows.size != 3 || rows.first().config[SemanticsProperties.ToggleableState] != firstState) {
                            return@onActivity
                        }
                        assertEquals(listOf("圖片 1", "影片 1", "圖片 2"), rows.map { it.label() })
                        assertEquals(listOf(firstState, ToggleableState.On, ToggleableState.On),
                            rows.map { it.config[SemanticsProperties.ToggleableState] })
                        val target = nodes.single { it.label() == label }
                        check(target.config[SemanticsActions.OnClick].action!!.invoke())
                        clicked = true
                    }
                    if (!clicked) delay(50)
                }
            }

            clickAfterSelection(ToggleableState.On, "圖片 1")
            clickAfterSelection(ToggleableState.Off, "儲存貼文")
            val (preview, selection) = withTimeout(5_000L) { backup.await() }
            assertEquals(listOf(false, true, true), preview.selectedAttachments(selection))
            assertEquals(listOf(video, last), preview.withMediaSelection(selection).media)
        }
    }
}
