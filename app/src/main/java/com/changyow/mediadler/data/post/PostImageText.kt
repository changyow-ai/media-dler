package com.changyow.mediadler.data.post

import android.database.sqlite.SQLiteDatabase
import android.graphics.ImageDecoder
import com.changyow.mediadler.data.LocalTextRecognizer
import java.io.Closeable
import java.io.File
import java.security.MessageDigest
import java.util.Base64

internal class PostImageText(database: File) : Closeable {
    private val db = SQLiteDatabase.openOrCreateDatabase(database, null)
    private val ocr = LocalTextRecognizer()
    private val unused = mutableSetOf<String>()

    init {
        db.execSQL("CREATE TABLE IF NOT EXISTS images (digest TEXT PRIMARY KEY, text TEXT NOT NULL)")
        db.rawQuery("SELECT digest FROM images", null).use { rows ->
            while (rows.moveToNext()) unused.add(rows.getString(0))
        }
    }

    fun read(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count == -1) break
                digest.update(buffer, 0, count)
            }
        }
        val key = Base64.getEncoder().encodeToString(digest.digest())
        unused.remove(key)
        db.rawQuery("SELECT text FROM images WHERE digest = ?", arrayOf(key)).use {
            if (it.moveToFirst()) return it.getString(0)
        }
        val image = ImageDecoder.decodeBitmap(ImageDecoder.createSource(file)) { decoder, info, _ ->
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            val maxSide = maxOf(info.size.width, info.size.height)
            decoder.setTargetSampleSize((maxSide + 3071) / 3072)
        }
        val text = ocr.recognize(image).text
        db.execSQL("INSERT OR REPLACE INTO images VALUES (?, ?)", arrayOf(key, text))
        return text
    }

    fun prune() {
        if (unused.isEmpty()) return
        db.beginTransaction()
        try {
            unused.forEach { db.delete("images", "digest = ?", arrayOf(it)) }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    override fun close() {
        ocr.close()
        db.close()
    }
}
