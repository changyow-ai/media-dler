package com.changyow.mediadler.data.post

import android.database.sqlite.SQLiteDatabase
import java.io.File
import java.security.MessageDigest
import java.util.Base64
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

private const val NOTE = "備註"

internal val PostMediaHit.isNote: Boolean get() = label == NOTE

internal class PostFullText(private val db: SQLiteDatabase) {
    private val existing = mutableMapOf<String, String>()

    init {
        db.execSQL("CREATE TABLE IF NOT EXISTS post_versions (owner TEXT PRIMARY KEY, version TEXT NOT NULL)")
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS passages (" +
                "owner TEXT NOT NULL, position INTEGER NOT NULL, label TEXT NOT NULL, content TEXT NOT NULL, " +
                "folded TEXT NOT NULL, PRIMARY KEY(owner, position))",
        )
        db.rawQuery("SELECT owner, version FROM post_versions", null).use { rows ->
            while (rows.moveToNext()) existing[rows.getString(0)] = rows.getString(1)
        }
    }

    fun update(key: String, name: String, main: PostMarkdownDocument, article: PostMarkdownDocument?): String {
        val fields = buildList<Pair<String, String>> {
            fun field(label: String, value: String?) {
                if (!value.isNullOrBlank()) add(label to value)
            }
            field(BODY, main.text)
            article?.sections?.filterIsInstance<PostMarkdownSection.Paragraph>()?.forEach { section ->
                section.text.articleText().lineSequence().forEach { line -> field(ARTICLE, line) }
            }
            field(NOTE, main.note)
            field("分類", main.category)
            field("短標題", main.labels.shortTitle)
            main.labels.tags.forEach { field("標籤", it) }
            field("文章標題", main.articleTitle)
            field("作者", main.author)
            field("連結", main.sourceUrl)
            field("平台", main.sourceUrl?.let { SocialPostPlatform.fromUrl(it)?.label })
            field("檔名", name)
        }
        val digest = MessageDigest.getInstance("SHA-256")
        for ((label, value) in fields) {
            digest.update(label.toByteArray())
            digest.update(value.toByteArray())
            digest.update(0)
        }
        val version = Base64.getEncoder().encodeToString(digest.digest())
        if (existing.remove(key) == version) return version
        db.beginTransaction()
        try {
            db.delete("passages", "owner = ?", arrayOf(key))
            db.compileStatement("INSERT INTO passages VALUES (?, ?, ?, ?, ?)").use { insert ->
                insert.bindString(1, key)
                fields.forEachIndexed { position, (label, content) ->
                    insert.bindLong(2, position.toLong())
                    insert.bindString(3, label)
                    insert.bindString(4, content)
                    insert.bindString(5, content.lowercase())
                    insert.executeInsert()
                }
            }
            db.execSQL("INSERT OR REPLACE INTO post_versions VALUES (?, ?)", arrayOf(key, version))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return version
    }

    fun prune() {
        if (existing.isEmpty()) return
        db.beginTransaction()
        try {
            for (key in existing.keys) {
                db.delete("passages", "owner = ?", arrayOf(key))
                db.delete("post_versions", "owner = ?", arrayOf(key))
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    companion object {
        private const val BODY = "正文"
        private const val ARTICLE = "X 文章"

        fun primaryHit(matches: Map<String, PostMediaHit>): PostMediaHit {
            val hit = matches.values.firstOrNull { it.label == BODY || it.article }
                ?: matches.values.firstOrNull { it.isNote }
                ?: return matches.values.first()
            return hit.copy(terms = matches.filterValues { it.label == hit.label }.keys.toList())
        }

        suspend fun find(database: File, terms: List<String>, active: Set<String>): Map<String, Map<String, PostMediaHit>> {
            val matches = mutableMapOf<String, MutableMap<String, PostMediaHit>>()
            if (active.isEmpty()) return matches
            val context = currentCoroutineContext()
            SQLiteDatabase.openDatabase(database.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
                for (term in terms) {
                    context.ensureActive()
                    db.rawQuery(
                        "SELECT owner, label, offset, substr(content, max(1, offset - 30), length(?) + 90), length(content) " +
                            "FROM (SELECT owner, position, label, content, instr(folded, ?) AS offset FROM passages) " +
                            "WHERE offset > 0 ORDER BY owner, position",
                        arrayOf(term, term.lowercase()),
                    ).use { rows ->
                        while (rows.moveToNext()) {
                            context.ensureActive()
                            val key = rows.getString(0)
                            if (key !in active) continue
                            val found = matches.getOrPut(key) { mutableMapOf() }
                            if (term in found) continue
                            val label = rows.getString(1)
                            val start = (rows.getInt(2) - 31).coerceAtLeast(0)
                            val excerpt = rows.getString(3)
                            val snippet = (if (start > 0) "…" else "") + excerpt.trim().replace('\n', ' ') +
                                (if (start + excerpt.codePointCount(0, excerpt.length) < rows.getInt(4)) "…" else "")
                            found[term] = PostMediaHit(-1, label == ARTICLE, label, snippet, null)
                        }
                    }
                }
            }
            return matches
        }
    }
}
