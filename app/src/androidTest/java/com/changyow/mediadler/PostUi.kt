package com.changyow.mediadler

import android.app.Instrumentation
import android.graphics.Bitmap
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inspector.WindowInspector
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.core.view.allViews
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlinx.coroutines.delay

@androidx.annotation.RequiresApi(29)
internal fun visiblePostNodes() = WindowInspector.getGlobalWindowViews().filter { it.hasWindowFocus() }
    .flatMap { it.allViews.filterIsInstance<ViewRootForTest>().toList() }
    .filterNot { it.hasPendingMeasureOrLayout }
    .flatMap { it.semanticsOwner.getAllSemanticsNodes(mergingEnabled = true) }
    .filterNot { it.boundsInWindow.isEmpty }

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

internal suspend fun postNode(label: String) = InstrumentationRegistry.getInstrumentation().awaitPostNode(label) {
    !it.isEditable && (it.text?.toString() == label || it.contentDescription?.toString() == label)
}

internal suspend fun clickPostNode(label: String) {
    val action = generateSequence(postNode(label)) { it.parent }.first { it.isEnabled && it.isClickable }
    check(action.performAction(AccessibilityNodeInfo.ACTION_CLICK))
}

internal suspend fun enterPostText(value: String, match: (AccessibilityNodeInfo) -> Boolean = { true }) {
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    val field = instrumentation.awaitPostNode("input") { it.isEditable && match(it) }
    check(field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
        putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value)
    }))
    instrumentation.awaitPostNode(value) { it.isEditable && it.text?.contains(value) == true }
}

internal fun captureCollection(label: String) {
    if (InstrumentationRegistry.getArguments().getString("collectionScreenshots") != "true") return
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    instrumentation.uiAutomation.waitForIdle(350, 5_000)
    val screenshot = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
    File(instrumentation.targetContext.filesDir, "collection-$label.png").outputStream().use {
        check(screenshot.compress(Bitmap.CompressFormat.PNG, 100, it))
    }
    screenshot.recycle()
}
