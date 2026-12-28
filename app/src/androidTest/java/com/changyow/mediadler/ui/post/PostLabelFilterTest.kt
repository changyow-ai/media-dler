package com.changyow.mediadler.ui.post

import android.content.Intent
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.changyow.mediadler.MainActivity
import com.changyow.mediadler.appContainer
import com.changyow.mediadler.captureCollection
import com.changyow.mediadler.clickPostNode
import com.changyow.mediadler.data.post.PostLabels
import com.changyow.mediadler.data.post.PostMetadata
import com.changyow.mediadler.data.post.SocialPost
import com.changyow.mediadler.enterPostText
import com.changyow.mediadler.postNode
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PostLabelFilterTest {
    @Test
    fun combinesExactTagWithAuthorAndKeywordSearch() = runBlocking<Unit> {
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposablePostFixture") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val container = context.appContainer
        val saved = mutableListOf<String>()
        suspend fun save(post: SocialPost, labels: PostLabels) {
            val archive = container.postArchives.save(post)
            saved += archive.id
            container.postEdits.save(archive.id, PostMetadata(null, null, labels))
        }
        try {
            save(SocialPost("https://x.com/i/status/69111", "東口集合", "安琪"), PostLabels("新宿車站", listOf("東京都", "交通")))
            save(SocialPost("https://x.com/i/status/69112", "河畔門市", "小文"), PostLabels("鴨川咖啡", listOf("京都", "美食")))
            save(SocialPost("https://x.com/i/status/69113", "渡月橋畔", "安琪"), PostLabels("嵐山日記", listOf("京都", "賞楓")))
            val intent = Intent(context, MainActivity::class.java).putExtra(MainActivity.EXTRA_OPEN_POST_ARCHIVES, true)
            ActivityScenario.launch<MainActivity>(intent).use {
                enterPostText("嵐山 賞楓")
                postNode("嵐山日記")
                clickPostNode("#京都")
                enterPostText("鴨川")
                postNode("鴨川咖啡")
                clickPostNode("篩選收藏")
                postNode("開始日期")
                enterPostText("安琪")
                clickPostNode("套用")
                postNode("找不到符合搜尋的備份")
                clickPostNode("清除搜尋")
                postNode("嵐山日記")
                captureCollection("label-author")
                enterPostText("新宿")
                postNode("找不到符合搜尋的備份")
                clickPostNode("#京都")
                postNode("新宿車站")
                enterPostText("鴨川")
                postNode("找不到符合搜尋的備份")
                clickPostNode("安琪")
                postNode("鴨川咖啡")
            }
        } finally {
            saved.forEach { check(container.postArchives.delete(it)) }
        }
    }
}
