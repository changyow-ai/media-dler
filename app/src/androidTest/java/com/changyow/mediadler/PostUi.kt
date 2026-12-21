package com.changyow.mediadler

import android.app.Instrumentation
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.delay

internal suspend fun Instrumentation.awaitPostNode(
    label: String,
    match: (AccessibilityNodeInfo) -> Boolean,
): AccessibilityNodeInfo {
    fun find(view: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (view == null) return null
        if (match(view)) return view
        return (0 until view.childCount).firstNotNullOfOrNull { find(view.getChild(it)) }
    }
    repeat(150) {
        find(uiAutomation.rootInActiveWindow)?.let { return it }
        delay(100)
    }
    error("Missing $label")
}
