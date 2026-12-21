package com.changyow.mediadler.data.semantic

import android.database.sqlite.SQLiteDatabase
import java.io.File
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.Base64
import kotlin.math.sqrt
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal data class SemanticPassage(val key: String, val text: String) {
    val digest: String = Base64.getEncoder().encodeToString(
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray()),
    )
}

internal data class SemanticHit(val key: String, val text: String, val score: Float)

internal fun semanticPassages(key: String, text: String): List<SemanticPassage> = buildList {
    for (paragraph in text.lineSequence()) {
        var start = 0
        while (start < paragraph.length) {
            var end = start
            var boundary = start
            var length = 0
            while (end < paragraph.length && length < 220) {
                end += Character.charCount(paragraph.codePointAt(end))
                length++
                if (length >= 110 && paragraph[end - 1] in "。！？；.!?; ") boundary = end
            }
            if (end < paragraph.length && boundary > start) end = boundary
            val excerpt = paragraph.substring(start, end).trim()
            if (excerpt.isNotEmpty()) add(SemanticPassage(key, excerpt))
            start = end
        }
    }
}

internal class SemanticIndex(
    private val file: File,
    model: String,
    private val dimensions: Int,
) {
    private val version = "$model/$dimensions"

    suspend fun search(
        query: String,
        passages: List<SemanticPassage>,
        encode: (String, Boolean) -> FloatArray,
        complete: Boolean = true,
        onProgress: (Int, Int) -> Unit = { _, _ -> },
    ): List<SemanticHit> {
        val context = currentCoroutineContext()
        val queryVector = normalized(encode(query, true), dimensions)
        val pending = passages.associateByTo(linkedMapOf(), SemanticPassage::digest)
        val scores = mutableMapOf<String, Float>()
        fun score(digest: String, vector: FloatArray) {
            var similarity = 0f
            for (i in queryVector.indices) similarity += queryVector[i] * vector[i]
            scores[digest] = similarity
        }
        SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
            db.execSQL("CREATE TABLE IF NOT EXISTS vectors (version TEXT, digest TEXT, vector BLOB, PRIMARY KEY(version, digest))")
            val obsolete = mutableListOf<String>()
            db.rawQuery("SELECT digest, vector FROM vectors WHERE version = ?", arrayOf(version)).use { rows ->
                val vector = FloatArray(dimensions)
                while (rows.moveToNext()) {
                    context.ensureActive()
                    val digest = rows.getString(0)
                    if (pending.remove(digest) == null) {
                        if (complete) obsolete += digest
                    } else {
                        ByteBuffer.wrap(rows.getBlob(1)).asFloatBuffer().get(vector)
                        score(digest, vector)
                    }
                }
            }
            val buffer = ByteBuffer.allocate(dimensions * Float.SIZE_BYTES)
            db.compileStatement("INSERT OR REPLACE INTO vectors VALUES (?, ?, ?)").use { insert ->
                insert.bindString(1, version)
                pending.entries.forEachIndexed { index, (digest, passage) ->
                    context.ensureActive()
                    onProgress(index + 1, pending.size)
                    val vector = normalized(encode(passage.text, false), dimensions)
                    buffer.asFloatBuffer().put(vector)
                    insert.bindString(2, digest)
                    insert.bindBlob(3, buffer.array())
                    insert.executeInsert()
                    score(digest, vector)
                }
            }
            for (digest in obsolete) {
                context.ensureActive()
                db.delete("vectors", "version = ? AND digest = ?", arrayOf(version, digest))
            }
        }
        return passages.groupBy(SemanticPassage::key).map { (key, candidates) ->
            val best = candidates.maxBy { scores.getValue(it.digest) }
            SemanticHit(key, best.text, scores.getValue(best.digest))
        }.sortedByDescending(SemanticHit::score)
    }
}

internal fun normalized(vector: FloatArray, dimensions: Int): FloatArray {
    require(vector.size == dimensions)
    val norm = sqrt(vector.sumOf { it.toDouble() * it }).toFloat()
    require(norm.isFinite() && norm > 0f)
    return FloatArray(dimensions) { vector[it] / norm }
}
