package com.changyow.mediadler.data.semantic

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.icu.text.BreakIterator
import com.changyow.mediadler.core.transcribe.ModelIntegrity
import com.github.houbb.opencc4j.support.datamap.impl.DataMaps
import java.io.Closeable
import java.io.File
import java.net.URL
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal class E5Encoder(context: Context) : Closeable {
    private val directory = directory(context)
    val tokenizer = tokenizer(directory)
    private val environment = OrtEnvironment.getEnvironment()
    private val session = OrtSession.SessionOptions().use { options ->
        options.setIntraOpNumThreads(2)
        environment.createSession(directory.resolve("model_quantized.onnx").path, options)
    }

    fun encode(text: String, query: Boolean): FloatArray {
        if (!query) return embed("passage: $text")
        val anchor = if (text.any { it in '\u4e00'..'\u9fff' }) "關於" else "about"
        val languageBaseline = baselines.computeIfAbsent(anchor) {
            normalized(embed("query: $it"), DIMENSION)
        }
        val term = compoundTerm(text)
        val phrase = if (term == null) text else {
            val variant = DataMaps.taiwanSelf().tsPhrase()[term]?.first()?.let { text.replace(term, it) }
            anchor + if (variant != null && tokenizer.encode(variant).size < tokenizer.encode(text).size) variant else text
        }
        val vector = normalized(embed("query: $phrase"), DIMENSION)
        val centered = FloatArray(DIMENSION) { vector[it] - 0.5f * languageBaseline[it] }
        if (term == null) return centered
        val context = normalized(centered, DIMENSION)
        val keyword = normalized(embed("query: $term"), DIMENSION)
        return FloatArray(DIMENSION) { context[it] + keyword[it] - languageBaseline[it] }
    }

    private fun compoundTerm(text: String): String? {
        if (text.any { it !in '\u4e00'..'\u9fff' }) return null
        val words = BreakIterator.getWordInstance(Locale.TAIWAN)
        words.setText(text)
        var start = words.first()
        var longest = ""
        while (true) {
            val end = words.next()
            if (end == BreakIterator.DONE) break
            if (end - start >= longest.length) longest = text.substring(start, end)
            start = end
        }
        return longest.takeIf { it.length in 2 until text.length }
    }

    private fun embed(text: String): FloatArray {
        val ids = tokenizer.encode(text)
        val count = ids.size
        val embedding = FloatArray(DIMENSION)
        OnnxTensor.createTensor(environment, arrayOf(ids)).use { input ->
            OnnxTensor.createTensor(environment, arrayOf(LongArray(count) { 1L })).use { mask ->
                OnnxTensor.createTensor(environment, arrayOf(LongArray(count))).use { type ->
                    session.run(mapOf("input_ids" to input, "attention_mask" to mask, "token_type_ids" to type)).use { output ->
                        val hidden = (output[0] as OnnxTensor).floatBuffer
                        repeat(count) {
                            for (d in embedding.indices) embedding[d] += hidden.get()
                        }
                    }
                }
            }
        }
        for (d in embedding.indices) embedding[d] /= count.toFloat()
        return embedding
    }

    override fun close() = session.close()

    companion object {
        private const val REVISION = "761b726dd34fb83930e26aab4e9ac3899aa1fa78"
        const val MODEL = "Xenova/multilingual-e5-small@$REVISION/model_quantized.onnx"
        const val DIMENSION = 384
        private val baselines = ConcurrentHashMap<String, FloatArray>()
        private var sharedTokenizer: E5Tokenizer? = null

        @Synchronized
        private fun tokenizer(directory: File): E5Tokenizer = sharedTokenizer
            ?: E5Tokenizer(directory.resolve("sentencepiece.bpe.model").readBytes()).also { sharedTokenizer = it }

        private val files = listOf(
            ModelFile("onnx/model_quantized.onnx", 118_308_185, "f80102d3f2a1229f387d3c81909990d8945513e347b0eab049f7de3c6f98c193"),
            ModelFile("sentencepiece.bpe.model", 5_069_051, "cfc8146abe2a0488e9e2a0c56de7952f7c11ab059eca145a0a727afce0db2865"),
        )
        val DOWNLOAD_BYTES = files.sumOf { it.bytes }
        private val installation = Mutex()

        private data class ModelFile(val path: String, val bytes: Long, val sha256: String) {
            fun target(directory: File) = directory.resolve(path.substringAfterLast('/'))
        }

        private fun directory(context: Context) = File(context.noBackupFilesDir, "models/e5/$REVISION")

        fun installed(context: Context): Boolean = files.all { it.target(directory(context)).length() == it.bytes }

        suspend fun install(context: Context, onProgress: (Float) -> Unit) = withContext(Dispatchers.IO) {
            installation.withLock {
                val directory = directory(context)
                directory.mkdirs()
                var received = 0L
                for (file in files) {
                    val target = file.target(directory)
                    if (target.length() == file.bytes) {
                        received += file.bytes
                        continue
                    }
                    val part = directory.resolve("${target.name}.part")
                    try {
                        val connection = URL("https://huggingface.co/Xenova/multilingual-e5-small/resolve/$REVISION/${file.path}")
                            .openConnection().apply {
                                connectTimeout = 30_000
                                readTimeout = 60_000
                            }
                        connection.getInputStream().use { input ->
                            part.outputStream().use { output ->
                                val buffer = ByteArray(64 * 1024)
                                while (true) {
                                    ensureActive()
                                    val size = input.read(buffer)
                                    if (size < 0) break
                                    output.write(buffer, 0, size)
                                    received += size
                                    onProgress(received.toFloat() / DOWNLOAD_BYTES)
                                }
                            }
                        }
                        ModelIntegrity.verify(part, file.bytes, file.sha256)
                        check(part.renameTo(target)) { "無法儲存搜尋模型" }
                    } finally {
                        part.delete()
                    }
                }
            }
        }
    }
}
