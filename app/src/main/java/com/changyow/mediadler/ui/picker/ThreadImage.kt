package com.changyow.mediadler.ui.picker

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.BitmapDrawable
import android.net.Uri
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import androidx.core.graphics.withSave
import androidx.core.graphics.withTranslation
import coil.size.Precision
import com.changyow.mediadler.data.post.PostArticle
import com.changyow.mediadler.data.post.PostArticleBlock
import com.changyow.mediadler.data.post.PostEntry
import com.changyow.mediadler.data.post.PostMarkdownAttachment
import com.changyow.mediadler.data.post.PostMarkdownDocument
import com.changyow.mediadler.data.post.PostMarkdownSection
import com.changyow.mediadler.data.post.PostMedia
import com.changyow.mediadler.data.post.PostMediaKind
import com.changyow.mediadler.data.post.SocialPost
import com.changyow.mediadler.data.post.articleHeading
import com.changyow.mediadler.data.post.articleText
import com.changyow.mediadler.data.post.interruptionLabel
import com.changyow.mediadler.data.post.postDateLabel
import com.changyow.mediadler.data.post.postEntryLabel
import com.changyow.mediadler.data.post.postHttpsUri
import com.changyow.mediadler.data.post.unescapePostMarkdown
import com.changyow.mediadler.data.post.withSelectedAttachments
import com.changyow.mediadler.stagePostShare
import java.io.File
import java.io.IOException
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

private const val WIDTH = 1080
private const val LEFT = 102
private const val RIGHT = 1029
private const val MAX_PIXELS = 9_000_000
private const val MAX_HEIGHT = 16_384
private const val MIN_WIDTH = 360
private const val TILE_HEIGHT = 3072

internal data class ThreadImage(val file: File, val width: Int, val height: Int, val tiles: List<Bitmap>)

private fun PostMarkdownDocument.imageEntries(articles: PostMarkdownDocument?): List<PostEntry> {
    fun PostMarkdownAttachment.image(): PostMedia? {
        if (isVideo || uri == null) return null
        return PostMedia(uri.toString(), PostMediaKind.IMAGE)
    }

    val media = attachments.iterator()
    var articleNumber = 0
    return entries.map { entry ->
        val photos = List(entry.mediaCount) { media.next() }.mapNotNull { it.image() }
        val inline = mutableListOf<PostMedia>()
        val article = entry.articleTitle?.articleHeading()?.let { title ->
            val saved = articles?.article(++articleNumber)?.takeIf { it.title.articleHeading() == title }
            val link = saved?.sourceUrl ?: entry.sourceUrl ?: sourceUrl ?: return@let null
            val blocks = saved?.sections.orEmpty().mapNotNull { section ->
                when (section) {
                    is PostMarkdownSection.Paragraph -> PostArticleBlock.Text(section.markdown)
                    is PostMarkdownAttachment -> section.image()?.let { image ->
                        inline += image
                        PostArticleBlock.Media(image.url)
                    }
                }
            }
            PostArticle(link, title, blocks)
        }
        PostEntry(entry.id, entry.sourceUrl, entry.text, entry.author, entry.publishedAt, entry.replyTo,
            entry.quote, photos, article, inline)
    }
}

internal class ThreadImageContent private constructor(
    sources: List<PostEntry>,
    val interruption: String?,
    val saved: Boolean,
) {
    constructor(post: SocialPost, excluded: IntArray) : this(
        post.withSelectedAttachments(post.media.indices.map { it !in excluded }).entries,
        post.interruptionLabel,
        false,
    )

    constructor(document: PostMarkdownDocument, articles: PostMarkdownDocument?) : this(
        document.imageEntries(articles),
        if (document.threadInterrupted) interruptionLabel(document.entries.size) else null,
        true,
    )

    private val segments = mutableListOf<PostParagraph>()
    val paragraphs: List<PostParagraph> get() = segments
    val entries = sources.mapIndexed { index, entry -> Entry(index, entry) }
    val imageCount = sources.sumOf { entry ->
        (entry.media + entry.articleMedia).count { it.kind == PostMediaKind.IMAGE }
    }

    inner class Entry(private val index: Int, val source: PostEntry) {
        val body = text(source.text)
        val quote = source.quote?.let { text(it.text) }
        val title = source.article?.let { text(it.title, isTitle = true) }
        val articleText = source.article?.blocks?.mapNotNull { block ->
            if (block is PostArticleBlock.Text) text(block.markdown.articleText().unescapePostMarkdown()) else null
        }

        private fun text(value: String, isTitle: Boolean = false): Text {
            val ranges = if (saved) emptyList() else value.translationRanges()
            val firstId = segments.size + 1
            ranges.forEachIndexed { offset, range ->
                segments.add(PostParagraph(firstId + offset, value.substring(range), isTitle, index))
            }
            return Text(value, firstId, ranges)
        }
    }

    class Text(private val original: String, private val firstId: Int, private val ranges: List<IntRange>) {
        fun display(translations: Map<Int, String>?): String {
            if (translations == null) return original
            return buildString {
                var start = 0
                ranges.forEachIndexed { offset, range ->
                    append(original, start, range.first)
                    append(translations.getValue(firstId + offset))
                    start = range.last + 1
                }
                append(original, start, original.length)
            }
        }
    }
}

internal suspend fun Context.createThreadImage(
    platform: String,
    content: ThreadImageContent,
    translations: Map<Int, String>?,
): ThreadImage = withContext(Dispatchers.IO) {
    val imageCount = content.imageCount
    val imageWidth = minOf(RIGHT - LEFT, sqrt(MAX_PIXELS / (2.0 * imageCount.coerceAtLeast(1))).toInt())
    val ink = 0xff17201d.toInt()
    val teal = 0xff006b5e.toInt()
    val muted = 0xff51635c.toInt()
    val layers = mutableListOf<Canvas.() -> Unit>()
    val nodes = mutableListOf<Int>()
    var y = 34

    fun text(
        value: String,
        size: Int,
        color: Int = ink,
        bold: Boolean = false,
        left: Int = LEFT,
        right: Int = RIGHT,
        align: Layout.Alignment = Layout.Alignment.ALIGN_NORMAL,
    ): Int {
        val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = size.toFloat()
            this.color = color
            if (bold) typeface = Typeface.DEFAULT_BOLD
        }
        val layout = StaticLayout.Builder.obtain(value, 0, value.length, paint, right - left)
            .setAlignment(align)
            .setIncludePad(false)
            .setUseLineSpacingFromFallbacks(true)
            .setLineSpacing(0f, 1.16f)
            .build()
        val top = y
        layers += { withTranslation(left.toFloat(), top.toFloat()) { layout.draw(this) } }
        return layout.height
    }

    fun paragraph(value: String, size: Int = 49, color: Int = ink, bold: Boolean = false, left: Int = LEFT) {
        if (value.isBlank()) return
        y += 24
        y += text(value, size, color, bold, left)
    }

    suspend fun image(item: PostMedia, index: Int) {
        if (item.kind != PostMediaKind.IMAGE) return
        val uri = Uri.parse(item.url)
        val allowed = if (content.saved) uri.scheme == "file" else postHttpsUri(item.url) != null
        val drawable = if (allowed) {
            loadPostImage(uri, item.headers, imageWidth, imageWidth * 2, Precision.EXACT).drawable
        } else null
        val bitmap = (drawable as? BitmapDrawable)?.bitmap
        if (bitmap == null) {
            if (!content.saved) throw IOException("${postEntryLabel(index)}的圖片無法讀取，請重試或取消勾選該圖片。")
            paragraph("備份圖片無法開啟", 34, muted)
            return
        }
        y += 32
        val bounds = RectF(LEFT.toFloat(), y.toFloat(), RIGHT.toFloat(),
            y + (RIGHT - LEFT) * bitmap.height.toFloat() / bitmap.width)
        layers += {
            withSave {
                clipPath(Path().apply { addRoundRect(bounds, 30f, 30f, Path.Direction.CW) })
                drawBitmap(bitmap, null, bounds, Paint(Paint.FILTER_BITMAP_FLAG))
            }
        }
        y = bounds.bottom.roundToInt()
    }

    y += maxOf(
        text(platform, 57, bold = true, left = 48, right = 610),
        text("${content.entries.size} 則貼文", 45, teal, true, left = 610, align = Layout.Alignment.ALIGN_OPPOSITE),
    ) + 34
    val divider = y.toFloat()
    content.interruption?.let { paragraph(it, 40, 0xffb3261e.toInt()) }
    for ((index, item) in content.entries.withIndex()) {
        ensureActive()
        val entry = item.source
        y += if (index == 0) 52 else 90
        nodes += y + 29
        val date = entry.publishedAt?.postDateLabel()
        val byline = text(entry.author ?: postEntryLabel(index), 48, bold = true, right = if (date == null) RIGHT else 668)
        val time = if (date == null) 0 else text(date, 34, muted, left = 676, align = Layout.Alignment.ALIGN_OPPOSITE)
        y += maxOf(byline, time)
        paragraph(item.body.display(translations))
        entry.quote?.let { quote ->
            val start = y + 24
            paragraph(listOfNotNull("引用", quote.author, quote.publishedAt?.postDateLabel()).joinToString(" · "),
                38, teal, true, LEFT + 32)
            paragraph(checkNotNull(item.quote).display(translations), 44, left = LEFT + 32)
            quote.sourceUrl?.let { paragraph(it, 34, muted, left = LEFT + 32) }
            val end = y
            layers += { drawRect(LEFT.toFloat(), start.toFloat(), LEFT + 6f, end.toFloat(), Paint().apply { color = teal }) }
        }
        for (media in entry.media) image(media, index)
        entry.article?.let { article ->
            paragraph(checkNotNull(item.title).display(translations), 52, bold = true)
            val blocks = checkNotNull(item.articleText).iterator()
            val inline = entry.articleMedia.iterator()
            for (block in article.blocks) when (block) {
                is PostArticleBlock.Text -> paragraph(blocks.next().display(translations))
                is PostArticleBlock.Media -> image(inline.next(), index)
            }
            if (article.sourceUrl != entry.sourceUrl) paragraph(article.sourceUrl, 34, muted)
        }
        entry.sourceUrl?.let { paragraph(it, 34, muted) }
    }
    val height = y + 62
    val scale = minOf(1.0, sqrt(MAX_PIXELS / (WIDTH.toDouble() * height)), MAX_HEIGHT.toDouble() / height)
    if (WIDTH * scale < MIN_WIDTH) {
        throw IOException(if (imageCount == 0 || content.saved) "串文太長，無法產生單張長圖。" else "串文太長，請減少勾選的圖片後再試。")
    }
    val output = Bitmap.createBitmap((WIDTH * scale).roundToInt(), (height * scale).roundToInt(), Bitmap.Config.ARGB_8888)
    val canvas = Canvas(output)
    canvas.drawColor(Color.WHITE)
    canvas.scale(scale.toFloat(), scale.toFloat())
    val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    paint.color = 0xffd8e1da.toInt()
    canvas.drawRect(48f, divider, RIGHT.toFloat(), divider + 2, paint)
    paint.color = 0xff8cc8bb.toInt()
    canvas.drawRect(49f, nodes.first().toFloat(), 53f, nodes.last().toFloat(), paint)
    paint.color = teal
    nodes.forEach { canvas.drawCircle(51f, it.toFloat(), 13f, paint) }
    for (draw in layers) {
        ensureActive()
        draw(canvas)
    }
    layers.clear()
    val file = try {
        val name = if (translations == null) "${platform}串文" else "${platform}串文-繁中"
        stagePostShare(name, "png") { stream ->
            if (!output.compress(Bitmap.CompressFormat.PNG, 100, stream)) throw IOException("PNG encoding failed")
            ensureActive()
        }
    } catch (error: IOException) {
        throw IOException("無法寫入長圖，請確認儲存空間後再試。", error)
    }
    if (output.height <= TILE_HEIGHT) return@withContext ThreadImage(file, output.width, output.height, listOf(output))
    val tiles = (0 until output.height step TILE_HEIGHT).map { top ->
        Bitmap.createBitmap(output, 0, top, output.width, minOf(TILE_HEIGHT, output.height - top))
    }
    ThreadImage(file, output.width, output.height, tiles).also { output.recycle() }
}
