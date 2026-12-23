package com.changyow.mediadler.core.extract

import com.changyow.mediadler.core.download.DownloadPlanner
import com.changyow.mediadler.core.model.DownloadRequest
import com.changyow.mediadler.core.model.DownloadTarget
import com.changyow.mediadler.core.model.FormatSelection
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PlaybackPageTest {
    private val packed = """
        <video src="https://cdn.example/preview.mp4"></video>
        <script>eval(function(p,a,c,k,e,d){return p.replace(/\b\w+\b/g,function(w){return k[parseInt(w,a)]})}('0=\'1://2.3/4.5\';6="1://2.3/7.5?8=9+a";',11,11,'source720|https|cdn|example|720|m3u8|source|master|sig|one|two'.split('|'),0,{}))</script>
    """

    @Test fun packedPlayerKeepsTheMasterPlaylistForQualitySelection() {
        val page = checkNotNull(PlaybackPage.from("https://missav.ai/cn/demo-123?share=1#player"))
        val item = page.parse(packed)
        val plan = DownloadPlanner.plan(DownloadRequest(item, FormatSelection.CappedVideo(480)))
        assertEquals(DownloadTarget.DIRECT, item.downloadTarget)
        assertEquals("https://cdn.example/master.m3u8?sig=one+two", plan.resource.url)
        assertEquals("https://missav.ai/cn/demo-123", item.source.pageUrl)
        assertEquals(item.source.pageUrl, plan.resource.httpHeaders["Referer"])
        assertEquals(SpecialSources.USER_AGENT, plan.resource.httpHeaders["User-Agent"])
    }

    @Test fun missingPackedSymbolsDoNotFallBackToThePreview() {
        val page = checkNotNull(PlaybackPage.from("https://missav.ai/en/demo-123"))
        assertFailsWith<SitePageException> { page.parse(packed.replace("|master|", "|")) }
    }

    @Test fun inlinePlayerIgnoresOtherStreamsAndUsesThePagesMetadata() {
        val page = checkNotNull(PlaybackPage.from("https://jable.tv/videos/demo-123/"))
        val item = page.parse("""
            <title>Site</title><meta property="og:title" content="Test &amp; demo">
            <meta property="og:image" content="/cover.jpg">
            <script>var preview = 'https://cdn.example/preview.m3u8';</script>
            <script>var hlsUrl = 'https://cdn.example/video.m3u8?x=1&y=2';</script>
        """)
        assertEquals("https://cdn.example/video.m3u8?x=1&y=2", item.sourceUrl)
        assertEquals("Test & demo", item.title)
        assertEquals("https://jable.tv/cover.jpg", item.thumbnailUrl)
    }

    @Test fun verificationCannotSwitchVideosOrSites() {
        val page = checkNotNull(PlaybackPage.from("https://jable.tv/videos/demo-123/"))
        assertTrue(page.matches("https://jable.tv/videos/demo-123/?check=1"))
        assertFalse(page.matches("https://jable.tv/videos/demo-124/"))
        assertFalse(page.matches("https://missav.ai/cn/demo-123"))
        assertNull(PlaybackPage.from("https://jable.tv.example/videos/demo-123/"))
        assertNull(PlaybackPage.from("https://user@missav.ai/en/demo-123"))
        assertNull(PlaybackPage.from("https://jable.tv/videos/demo-123%2Fextra/"))
    }

    @Test fun rejectsUnsupportedPlaylistAddresses() {
        val page = checkNotNull(PlaybackPage.from("https://jable.tv/videos/demo-123/"))
        for (url in listOf("http://cdn.example/video.m3u8", "https://cdn.example/preview.mp4?as=.m3u8",
            "https://user@cdn.example/video.m3u8")) {
            assertFailsWith<SitePageException>(url) { page.parse("<script>var hlsUrl = '$url';</script>") }
        }
    }
}
