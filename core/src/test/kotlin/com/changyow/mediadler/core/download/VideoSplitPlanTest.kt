package com.changyow.mediadler.core.download

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class VideoSplitPlanTest {
    @Test fun cutsWithNoExtraFileAtTheEnd() {
        assertTrue(VideoSplitPlan.cutSeconds(600).isEmpty())
        assertEquals(listOf(600L), VideoSplitPlan.cutSeconds(601))
        assertEquals((600L..6600L step 600).toList(), VideoSplitPlan.cutSeconds(7200))
    }

    @Test fun capsTheNumberOfPartsEvenWhenDurationIsUnavailable() {
        assertEquals(15L, VideoSplitPlan.partMinutes(6 * 3600L))
        assertEquals((1800L..41400L step 1800).toList(), VideoSplitPlan.cutSeconds(12 * 3600L))
        assertEquals((600L..13800L step 600).toList(), VideoSplitPlan.cutSeconds(null))
    }
}
