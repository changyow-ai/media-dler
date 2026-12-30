package com.changyow.mediadler.ui.post

import android.content.Intent
import androidx.activity.compose.setContent
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.state.ToggleableState
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import com.changyow.mediadler.MainActivity
import com.changyow.mediadler.PostMarkdownActivity
import com.changyow.mediadler.appContainer
import com.changyow.mediadler.captureCollection
import com.changyow.mediadler.clickPostNode
import com.changyow.mediadler.core.model.ApiProfile
import com.changyow.mediadler.core.model.ApiProvider
import com.changyow.mediadler.core.model.PostAiConfig
import com.changyow.mediadler.data.post.PostArchive
import com.changyow.mediadler.data.post.PostArticle
import com.changyow.mediadler.data.post.PostArticleBlock
import com.changyow.mediadler.data.post.SocialPost
import com.changyow.mediadler.enterPostText
import com.changyow.mediadler.postNode
import com.changyow.mediadler.ui.theme.MediaDlerTheme
import com.changyow.mediadler.visiblePostNodes
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 29)
class LibraryQuestionDialogTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    @Test fun onlyConfirmedEvidenceIsSentAndEachCitationHighlightsItsOwnOriginal() = runBlocking<Unit> {
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposablePostFixture") == "true")
        val settings = context.appContainer.settingsRepository
        val original = settings.settings.first()
        val store = context.appContainer.postArchives
        check(original.postProfile == null && store.list(refresh = true).isEmpty())
        val profile = ApiProfile("library", "測試帳號", ApiProvider.OPENAI, "https://example.invalid", "fixture-key")
        val config = PostAiConfig(profile.id, "fixture-model", "low")
        val question = "之前收藏過哪些自架相簿方案？"
        val body = "自架相簿方案 Immich 支援同步。"
        val article = "PhotoPrism 自架相簿範例使用 List<String>。"
        val omitted = "相簿照片要定期備份。"
        val intro = "其他段落。".repeat(200)
        val saved = mutableListOf<PostArchive>()
        suspend fun save(post: SocialPost) {
            saved += store.save(post, "自架相簿私人備註")
        }
        try {
            save(SocialPost("https://x.com/i/status/751", "$intro\n$body\n$omitted", "同步筆記"))
            save(SocialPost("https://x.com/i/status/752", "進階教學", article = PostArticle(
                "https://x.com/i/article/752", " 安裝日誌 ",
                listOf(PostArticleBlock.Text("$intro\n\nPhotoPrism 自架相簿範例使用 List&lt;String&gt;。")),
            )))
            save(SocialPost("https://x.com/i/status/753", "哪些醫療檢查需要空腹？"))
            val library = Intent(context, MainActivity::class.java).putExtra(MainActivity.EXTRA_OPEN_POST_ARCHIVES, true)
            ActivityScenario.launch<MainActivity>(library).use {
                enterPostText("找不到的關鍵字")
                postNode("找不到符合搜尋的備份")
                clickPostNode("貼文選項")
                clickPostNode("向收藏庫提問")
                postNode("請在「設定 → API 管理 → 貼文整理」選擇 OpenAI 金鑰與文字模型。")
                settings.update { it.copy(apiProfiles = it.apiProfiles + profile, postAi = config) }
                postNode("找出相關段落")
                enterPostText(question)
                clickPostNode("找出相關段落")
                postNode(article)
                postNode(body)
                captureCollection("library-question-unfiltered")
            }
            val inputs = CopyOnWriteArrayList<String>()
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { activity ->
                    activity.setContent {
                        MediaDlerTheme {
                            val scope = rememberCoroutineScope()
                            val search = remember { SemanticSearch(context, scope) { error(it) } }
                            LibraryQuestionDialog(saved.map { it.toListItem() }, saved, search, { selected, ai, input, _ ->
                                assertEquals(profile, selected)
                                assertEquals(config, ai)
                                inputs += input
                                when (inputs.size) {
                                    1 -> """[{"answer":"不存在的項目","sources":[3]}]"""
                                    2 -> """[{"answer":"Immich","sources":[1]},{"answer":"PhotoPrism","sources":[2]}]"""
                                    else -> "[]"
                                }
                            }) { activity.finish() }
                        }
                    }
                }
                enterPostText("量子力學")
                clickPostNode("找出相關段落")
                postNode("找不到相關原文，請換個關鍵字。")
                enterPostText(question)
                check(inputs.isEmpty())
                clickPostNode("找出相關段落")
                postNode("請至少選一段原文")
                postNode(omitted)
                review(emptySet(), body)
                review(setOf(body), body)
                review(emptySet(), body, article)
                review(setOf(body, article))
                captureCollection("library-question-consent")
                check(inputs.isEmpty())
                review(setOf(body, article), "送出")
                postNode("無法將回答對應到所選原文")
                clickPostNode("重試")
                postNode("Immich")
                postNode("PhotoPrism")
                val expected = """{"question":"$question","passages":{"1":"$body","2":"$article"}}"""
                assertEquals(listOf(expected, expected), inputs)
                captureCollection("library-question-answer")
                openCitation(body, "post")
                openCitation(article, "article")
                clickPostNode("再問一題")
                enterPostText("String")
                clickPostNode("找出相關段落")
                review(emptySet(), article)
                review(setOf(article), "送出")
                postNode("所選原文資訊不足，無法回答這個問題。")
            }
        } finally {
            settings.update { it.copy(apiProfiles = original.apiProfiles, postAi = original.postAi) }
            saved.forEach { check(store.delete(it.id)) }
        }
    }

    private suspend fun review(selected: Set<String>, vararg click: String) = awaitVisible { nodes ->
        val byText = nodes.mapNotNull { node ->
            node.config.getOrNull(SemanticsProperties.Text)?.singleOrNull()?.text?.let { it to node.config }
        }.toMap()
        val send = byText["送出"] ?: return@awaitVisible false
        if (send.contains(SemanticsProperties.Disabled) != selected.isEmpty()) return@awaitVisible false
        val checked = byText.filterValues { it.getOrNull(SemanticsProperties.ToggleableState) == ToggleableState.On }
        if (checked.keys != selected) return@awaitVisible false
        val targets = click.map { byText[it] ?: return@awaitVisible false }
        for (target in targets) check(target[SemanticsActions.OnClick].action!!.invoke())
        true
    }

    private suspend fun awaitVisible(matches: (List<SemanticsNode>) -> Boolean) = withTimeout(10_000) {
        var ready = false
        while (!ready) {
            instrumentation.runOnMainSync { ready = matches(visiblePostNodes()) }
            if (!ready) delay(100)
        }
    }

    private suspend fun openCitation(excerpt: String, name: String) {
        val reader = instrumentation.addMonitor(PostMarkdownActivity::class.java.name, null, false)
        clickPostNode(excerpt)
        val activity = checkNotNull(instrumentation.waitForMonitorWithTimeout(reader, 5_000))
        try {
            awaitVisible { nodes ->
                nodes.any { node ->
                    node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { text ->
                        text.spanStyles.any { text.text.substring(it.start, it.end) == excerpt }
                    }
                }
            }
            captureCollection("library-question-$name")
        } finally {
            instrumentation.runOnMainSync { activity.finish() }
        }
        postNode("收藏庫回答")
    }
}
