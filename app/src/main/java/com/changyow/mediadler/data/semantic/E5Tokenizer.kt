package com.changyow.mediadler.data.semantic

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

internal class E5Tokenizer(private val model: ByteArray) {
    private val pieceOffsets = IntArray(VOCABULARY_SIZE + 1)
    private val scores = FloatArray(pieceOffsets.size)
    private val table = IntArray(Integer.highestOneBit(pieceOffsets.size) shl 2)
    private val spaces = Regex(" +")
    private val data = ByteBuffer.wrap(model).order(ByteOrder.LITTLE_ENDIAN)
    private val normalizationTrie: Int
    private val replacements: Int
    private var maxBytes = 0

    init {
        for (id in 1 until pieceOffsets.size) {
            val end = protobufFieldEnd(PIECE_FIELD)
            if (id > UNKNOWN) {
                val tokenEnd = protobufFieldEnd(TEXT_FIELD)
                pieceOffsets[id] = data.position()
                val size = tokenEnd - data.position()
                maxBytes = maxOf(maxBytes, size)
                var hash = 0
                repeat(size) { hash = extendHash(hash, data.get()) }
                var slot = slot(hash)
                while (table[slot] != 0) slot = (slot + 1) and table.lastIndex
                table[slot] = id
                check(data.get().toInt() == SCORE_TAG)
                scores[id] = data.float
            }
            data.position(end)
        }
        scores[UNKNOWN] = scores.min() - UNKNOWN_PENALTY
        data.position(protobufFieldEnd(TRAINER_FIELD))
        protobufFieldEnd(NORMALIZER_FIELD)
        data.position(protobufFieldEnd(NAME_FIELD))
        protobufFieldEnd(CHARMAP_FIELD)
        val trieBytes = data.int
        normalizationTrie = data.position()
        replacements = normalizationTrie + trieBytes
    }

    private fun protobufFieldEnd(number: Int): Int {
        check(data.get().toInt() == (number shl 3 or 2))
        var size = 0
        var shift = 0
        do {
            val part = data.get().toInt()
            size = size or ((part and 127) shl shift)
            shift += 7
        } while (part < 0)
        return data.position() + size
    }

    private fun trieOffset(entry: Int) = (entry ushr 10) shl (if (entry and TRIE_LARGE_OFFSET != 0) 8 else 0)

    private fun normalize(text: String): ByteArray {
        val input = text.toByteArray()
        val output = ByteArrayOutputStream(input.size)
        var start = 0
        while (start < input.size) {
            var node = trieOffset(data.getInt(normalizationTrie))
            var replaceFrom = -1
            var consumed = 0
            for (pos in start until input.size) {
                val byte = input[pos].toInt() and 255
                node = node xor byte
                val entry = data.getInt(normalizationTrie + node * 4)
                if (entry < 0 || entry and 255 != byte) break
                node = node xor trieOffset(entry)
                if (entry and TRIE_HAS_VALUE != 0) {
                    replaceFrom = replacements + (data.getInt(normalizationTrie + node * 4) and Int.MAX_VALUE)
                    consumed = pos + 1 - start
                }
            }
            if (replaceFrom < 0) {
                do {
                    output.write(input[start++].toInt())
                } while (start < input.size && input[start].toInt() and 0xc0 == 0x80)
            } else {
                while (model[replaceFrom].toInt() != 0) output.write(model[replaceFrom++].toInt())
                start += consumed
            }
        }
        return ("▁" + output.toString("UTF-8").replace(spaces, "▁")).toByteArray()
    }

    private fun extendHash(hash: Int, byte: Byte) = (hash xor byte.toInt()) * FNV_PRIME

    private fun slot(hash: Int) = (hash xor (hash ushr 16)) and table.lastIndex

    private fun lookup(hash: Int, input: ByteArray, start: Int, end: Int): Int {
        var slot = slot(hash)
        while (true) {
            val id = table[slot]
            if (id == 0) return 0
            val offset = pieceOffsets[id]
            if (model[offset - 1].toInt() == end - start &&
                (start until end).all { input[it] == model[offset + it - start] }) return id
            slot = (slot + 1) and table.lastIndex
        }
    }

    fun encode(text: String): LongArray {
        val bytes = normalize(text)
        val best = DoubleArray(bytes.size + 1) { Double.NEGATIVE_INFINITY }
        val previous = IntArray(best.size)
        val token = IntArray(best.size)
        best[0] = 0.0
        for (start in bytes.indices) {
            if (!best[start].isFinite()) continue
            var hash = 0
            var first = true
            for (i in start until minOf(start + maxBytes, bytes.size)) {
                hash = extendHash(hash, bytes[i])
                val end = i + 1
                if (end < bytes.size && bytes[end].toInt() and 0xc0 == 0x80) continue
                var id = lookup(hash, bytes, start, end)
                if (first && id == 0) id = UNKNOWN
                first = false
                if (id == 0) continue
                val score = best[start] + scores[id]
                if (score > best[end]) {
                    best[end] = score
                    previous[end] = start
                    token[end] = id
                }
            }
        }
        val reversed = ArrayList<Int>()
        var pos = bytes.size
        while (pos > 0) {
            val id = token[pos]
            if (id != UNKNOWN || reversed.lastOrNull() != UNKNOWN) reversed.add(id)
            pos = previous[pos]
        }
        val length = minOf(reversed.size + 2, MAX_TOKENS)
        return LongArray(length) { i ->
            when (i) {
                0 -> 0L
                length - 1 -> 2L
                else -> reversed[reversed.size - i].toLong()
            }
        }
    }

    private companion object {
        const val VOCABULARY_SIZE = 250_000
        const val MAX_TOKENS = 512
        const val UNKNOWN = 3
        const val UNKNOWN_PENALTY = 10
        const val PIECE_FIELD = 1
        const val TRAINER_FIELD = 2
        const val NORMALIZER_FIELD = 3
        const val TEXT_FIELD = 1
        const val SCORE_TAG = 21
        const val NAME_FIELD = 1
        const val CHARMAP_FIELD = 2
        const val TRIE_HAS_VALUE = 1 shl 8
        const val TRIE_LARGE_OFFSET = 1 shl 9
        const val FNV_PRIME = 16_777_619
    }
}
