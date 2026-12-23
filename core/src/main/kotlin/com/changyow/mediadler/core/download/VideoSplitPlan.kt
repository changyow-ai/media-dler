package com.changyow.mediadler.core.download

object VideoSplitPlan {
    const val RECOMMEND_AFTER_SECONDS = 60L * 60
    const val MAX_PARTS = 24
    private const val DEFAULT_MINUTES = 10L

    fun partMinutes(durationSeconds: Long): Long {
        require(durationSeconds > 0)
        return maxOf(DEFAULT_MINUTES, 1 + (durationSeconds - 1) / (60 * MAX_PARTS))
    }

    fun cutSeconds(durationSeconds: Long?): List<Long> {
        val interval = (durationSeconds?.let(::partMinutes) ?: DEFAULT_MINUTES) * 60
        return (1 until MAX_PARTS).map { it * interval }.takeWhile { durationSeconds == null || it < durationSeconds }
    }
}
