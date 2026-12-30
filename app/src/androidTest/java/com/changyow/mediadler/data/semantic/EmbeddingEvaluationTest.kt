package com.changyow.mediadler.data.semantic

import android.net.ConnectivityManager
import android.os.Build
import android.os.Bundle
import android.os.Debug
import android.os.SystemClock.elapsedRealtime
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class EmbeddingEvaluationTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val samples = linkedMapOf(
        "京都賞楓" to listOf("京都の紅葉おすすめスポット", "京都で桜を楽しめる公園", "北海道の秋の絶景ドライブ"),
        "自架相簿" to listOf("How to self-host Google Photos alternatives", "How to self-host a personal blog", "Best editing apps for mobile photography"),
        "減肥" to listOf("체지방을 줄이는 효과적인 방법", "근육량을 늘리기 위한 운동", "간편하고 맛있는 아침 식사 레시피"),
        "passive income" to listOf("分享我每月領股息的投資方式", "調薪談判提高每月工作收入", "每月記帳與生活開銷規劃"),
    )
    private val holdout = linkedMapOf(
        "如何做酸種麵包" to listOf("A beginner's guide to sourdough bread", "How to bake banana muffins", "怎麼煮一碗味噌湯"),
        "巴黎地鐵票價" to listOf("Combien coûte un trajet en métro à Paris ?", "Billets de train Lyon-Marseille", "巴黎鐵塔夜景攝影教學"),
        "遺失護照" to listOf("Qué hacer si pierdes tu pasaporte en el extranjero", "Cómo renovar una visa de trabajo", "搭飛機如何託運行李"),
        "貓咪生病" to listOf("Dấu hiệu mèo bị ốm cần đi bác sĩ thú y", "Cách chăm sóc chó con mới sinh", "貓砂盆怎麼清乾淨"),
        "修理腳踏車煞車" to listOf("自転車のブレーキを自分で直す方法", "バイクのエンジンの点検", "公路車和登山車選擇指南"),
        "vegetarian restaurants" to listOf("東京で人気のベジタリアン料理店", "大阪の焼肉食べ放題", "Home-made Thai curry recipe"),
        "avoid credit card fraud" to listOf("防範信用卡盜刷的實用做法", "信用評等如何計算", "How to choose a debit card"),
        "office stretching" to listOf("사무실에서 할 수 있는 스트레칭", "체육관에서 하는 전신 운동", "Choosing ergonomic office furniture"),
        "solar power for homes" to listOf("Wie Sie Ihr Haus mit Solarstrom versorgen", "Energie sparen mit einer Wärmepumpe", "The future of nuclear power"),
        "sleeping through the night" to listOf("改善半夜頻繁醒來的睡眠問題", "怎樣安排午睡時間", "When to get up in the morning"),
    )
    private val probes = linkedMapOf(
        "如何清理咖啡機" to listOf("Descaling an espresso machine", "Grinding coffee beans at home", "如何清理烤箱"),
        "取消旅館訂房" to listOf("ホテルの予約をキャンセルする方法", "ホテルへの行き方", "取消航班需要多少手續費"),
        "手機電池更換" to listOf("Remplacer la batterie de votre smartphone", "Choisir un chargeur pour son téléphone", "如何更換汽車輪胎"),
        "防止番茄裂果" to listOf("How to keep tomatoes from splitting", "How to make tomato soup", "防止盆栽積水"),
        "train station lockers" to listOf("車站的行李寄物櫃使用指南", "車站附近的平價旅館", "How to buy a train ticket"),
        "waterproof hiking boots" to listOf("登山におすすめの防水シューズ", "登山用の軽量テント", "Waterproof watches for swimming"),
        "guitar tuning" to listOf("기타 조율하는 방법", "피아노 연습 방법", "Guitar chord charts"),
        "recover deleted files" to listOf("找回誤刪的檔案", "刪除重複照片", "Recover a forgotten password"),
    )
    private val topTwo = setOf("如何做酸種麵包", "修理腳踏車煞車", "vegetarian restaurants")
    private val passages = samples.values.flatten().mapIndexed { i, text -> SemanticPassage(i.toString(), text) }

    @Test
    fun multilingualSearch() = runBlocking {
        val arguments = InstrumentationRegistry.getArguments()
        assumeTrue(arguments.getString("evaluateE5") == "true")
        if (arguments.getString("downloadE5") == "true") E5Encoder.install(context) {}
        check(E5Encoder.installed(context))
        val network = context.getSystemService(ConnectivityManager::class.java)
        report("model=${E5Encoder.MODEL} device=${Build.MODEL} api=${Build.VERSION.SDK_INT} offline=${network.activeNetwork == null}")
        repeat(3) { run ->
            val file = File.createTempFile("e5-evaluation-", ".db", context.cacheDir)
            try {
                val index = SemanticIndex(file, E5Encoder.MODEL, E5Encoder.DIMENSION)
                val before = Debug.getPss()
                val start = elapsedRealtime()
                E5Encoder(context).use { encoder ->
                    val loaded = elapsedRealtime()
                    var newPassages = 0
                    val first = index.search(samples.keys.first(), passages, encoder::encode) { _, _ -> newPassages++ }
                    val built = elapsedRealtime()
                    check(first.size == passages.size && newPassages == passages.size)
                    report("run=$run loadMs=${loaded - start} firstQueryAndIndexMs=${built - loaded} passages=$newPassages bytes=${file.length()} pssBeforeKiB=$before pssOpenKiB=${Debug.getPss()}")
                    for ((query, targets) in samples) {
                        val launched = elapsedRealtime()
                        val results = index.search(query, passages, encoder::encode) { _, _ -> error("Unchanged passage encoded") }
                        val latency = elapsedRealtime() - launched
                        check(results.size == passages.size)
                        val rank = results.indexOfFirst { it.text == targets.first() } + 1
                        report("run=$run query=$query ms=$latency rank=$rank target=${targets.first()} top=${results.first().text} scores=${results.joinToString { it.key + '=' + it.score }}")
                        assertEquals(query, 1, rank)
                    }
                    val revised = passages.dropLast(1) + passages.last().copy(text = "本週記帳與生活開銷規劃")
                    var changed = 0
                    index.search(samples.keys.last(), revised, encoder::encode) { _, _ -> changed++ }
                    check(changed == 1)
                    if (run == 2) {
                        assertArrayEquals(
                            longArrayOf(0, 41, 1294, 12, 62, 48636, 64, 64770, 9, 9007, 5, 966, 169, 6087, 245212, 3, 247206, 2),
                            encoder.tokenizer.encode("query: A123/測試-app.7z～✓🫨🫨🚀"),
                        )
                        assertArrayEquals(
                            longArrayOf(0, 46692, 12, 38730, 6, 244785, 6, 246382, 4, 6401, 26216, 2),
                            encoder.tokenizer.encode("passage: AI 👩‍💻，㎞ café"),
                        )
                        assertArrayEquals(
                            longArrayOf(0, 46692, 12, 63985, 178370, 413, 29800, 80471, 210549, 1571, 29152, 2),
                            encoder.tokenizer.encode("passage: 체지방을 줄이는 효과적인 방법"),
                        )
                    }
                    for ((name, cases) in listOf("holdout" to holdout, "probe" to probes)) {
                        val unseen = cases.values.flatten().mapIndexed { i, text -> SemanticPassage(i.toString(), text) }
                        for ((query, targets) in cases) {
                            val results = index.search(query, unseen, encoder::encode)
                            val rank = results.indexOfFirst { it.text == targets.first() } + 1
                            check(rank > 0 && results.size == unseen.size)
                            report("$name run=$run query=$query rank=$rank target=${targets.first()} top=${results.first().text} targetScore=${results[rank - 1].score} topScore=${results.first().score}")
                            when (query) {
                                in topTwo -> assertTrue("$query ranked $rank, expected top two", rank <= 2)
                                in holdout -> assertEquals(query, 1, rank)
                            }
                        }
                    }
                }
                report("run=$run pssClosedKiB=${Debug.getPss()} offline=${network.activeNetwork == null} changed=1")
            } finally {
                file.delete()
            }
        }
    }

    private fun report(line: String) {
        instrumentation.sendStatus(0, Bundle().apply { putString("stream", "\n$line\n") })
    }
}
