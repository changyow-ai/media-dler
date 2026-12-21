package com.changyow.mediadler.data

import android.graphics.Bitmap
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import java.io.Closeable
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit

internal class LocalTextRecognizer : Closeable {
    private val client = lazy { TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build()) }

    fun recognize(bitmap: Bitmap): Text {
        val task = try {
            client.value.process(InputImage.fromBitmap(bitmap, 0))
        } catch (error: Exception) {
            bitmap.recycle()
            throw error
        }
        task.addOnCompleteListener(Executor { it.run() }) { bitmap.recycle() }
        return Tasks.await(task, 20, TimeUnit.SECONDS)
    }

    override fun close() {
        if (client.isInitialized()) client.value.close()
    }
}
