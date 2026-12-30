package com.changyow.mediadler.data.semantic

import android.database.sqlite.SQLiteDatabase
import java.io.File
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.Base64
import kotlin.math.sqrt
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal data class SemanticPassage(val key: String, val text: String, val article: Boolean = false) {
    val digest: String = Base64.getEncoder().encodeToString(
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray()),
    )
}

internal data class SemanticHit(val key: String, val text: String, val score: Float, val article: Boolean)

internal fun semanticPassages(key: String, text: String, article: Boolean = false): List<SemanticPassage> = buildList {
    text.forEachSemanticPassage { add(SemanticPassage(key, it, article)) }
}

internal fun String.semanticPassageOffset(passage: String): Int {
    var offset = 0
    forEachSemanticPassage { excerpt ->
        val start = indexOf(excerpt, offset)
        if (excerpt == passage) return start
        offset = start + excerpt.length
    }
    return -1
}

private inline fun String.forEachSemanticPassage(emit: (String) -> Unit) {
    for (paragraph in lineSequence()) {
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
            if (excerpt.isNotEmpty()) emit(excerpt)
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
        val queryVector = normalized(encode(query, true), dimensions)
        val scores = mutableMapOf<String, Float>()
        index(passages, encode, complete, onProgress) { digest, vector ->
            scores[digest] = queryVector.dot(vector)
        }
        return ranked(passages, scores)
    }

    suspend fun related(key: String, passages: List<SemanticPassage>): List<SemanticHit>? {
        if (!file.exists()) return null
        val context = currentCoroutineContext()
        val scores = mutableMapOf<String, Float>()
        return SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
            val otherModels = mutableSetOf<String>()
            if (db.version > 0) {
                db.rawQuery("SELECT owner FROM posts EXCEPT SELECT owner FROM posts WHERE version = ?", arrayOf(version)).use { rows ->
                    while (rows.moveToNext()) otherModels += rows.getString(0)
                }
            }
            if (key in otherModels) return null
            val candidates = passages.filterNot { it.key == key || it.key in otherModels }
            val wanted = candidates.mapTo(mutableSetOf(), SemanticPassage::digest)
            val source = passages.filter { it.key == key }.distinctBy(SemanticPassage::digest).map { passage ->
                context.ensureActive()
                db.rawQuery("SELECT vector FROM vectors WHERE version = ? AND digest = ?", arrayOf(version, passage.digest)).use {
                    if (!it.moveToFirst()) return null
                    FloatArray(dimensions).also { vector -> ByteBuffer.wrap(it.getBlob(0)).asFloatBuffer().get(vector) }
                }
            }
            require(source.isNotEmpty())
            db.rawQuery("SELECT digest, vector FROM vectors WHERE version = ?", arrayOf(version)).use { rows ->
                val vector = FloatArray(dimensions)
                while (rows.moveToNext()) {
                    context.ensureActive()
                    val digest = rows.getString(0)
                    if (digest !in wanted) continue
                    ByteBuffer.wrap(rows.getBlob(1)).asFloatBuffer().get(vector)
                    scores[digest] = source.maxOf { it.dot(vector) }
                }
            }
            ranked(candidates, scores)
        }
    }

    private fun indexedPosts(db: SQLiteDatabase): MutableSet<String> {
        val keys = mutableSetOf<String>()
        db.rawQuery("SELECT owner FROM posts WHERE version = ?", arrayOf(version)).use { rows ->
            while (rows.moveToNext()) keys += rows.getString(0)
        }
        return keys
    }

    private fun FloatArray.dot(other: FloatArray): Float {
        var similarity = 0f
        for (i in indices) similarity += this[i] * other[i]
        return similarity
    }

    private fun ranked(passages: List<SemanticPassage>, scores: Map<String, Float>): List<SemanticHit> =
        passages.groupBy(SemanticPassage::key).mapNotNull { (key, candidates) ->
            if (candidates.any { it.digest !in scores }) return@mapNotNull null
            val best = candidates.maxBy { scores.getValue(it.digest) }
            SemanticHit(key, best.text, scores.getValue(best.digest), best.article)
        }.sortedByDescending(SemanticHit::score)

    suspend fun index(
        passages: List<SemanticPassage>,
        encode: (String, Boolean) -> FloatArray,
        complete: Boolean = false,
        onProgress: (Int, Int) -> Unit = { _, _ -> },
        score: (String, FloatArray) -> Unit = { _, _ -> },
    ) {
        val context = currentCoroutineContext()
        val pending = passages.associateByTo(linkedMapOf(), SemanticPassage::digest)
        SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
            db.execSQL("CREATE TABLE IF NOT EXISTS vectors (version TEXT, digest TEXT, vector BLOB, PRIMARY KEY(version, digest))")
            if (db.version == 0) {
                db.execSQL("CREATE TABLE IF NOT EXISTS posts (version TEXT, owner TEXT, PRIMARY KEY(version, owner))")
                db.version = 1
            }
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
            val previous = indexedPosts(db)
            val current = passages.mapTo(mutableSetOf(), SemanticPassage::key)
            val additions = current - previous
            val removals = if (complete) previous - current else emptySet()
            if (additions.isEmpty() && removals.isEmpty()) return
            db.beginTransaction()
            try {
                for (key in additions) db.execSQL("INSERT INTO posts VALUES (?, ?)", arrayOf(version, key))
                for (key in removals) db.delete("posts", "version = ? AND owner = ?", arrayOf(version, key))
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }
    }
}

internal fun normalized(vector: FloatArray, dimensions: Int): FloatArray {
    require(vector.size == dimensions)
    val norm = sqrt(vector.sumOf { it.toDouble() * it }).toFloat()
    require(norm.isFinite() && norm > 0f)
    return FloatArray(dimensions) { vector[it] / norm }
}
