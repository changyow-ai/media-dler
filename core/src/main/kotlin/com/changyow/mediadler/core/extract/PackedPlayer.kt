package com.changyow.mediadler.core.extract

private const val DIGITS = "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ"
private val packedArguments = Regex("""\}\('((?:[^'\\]|\\.)++)',(\d+),(\d+),'([^']+)'\.split\('\|'\)""")
private val packedWord = Regex("""[A-Za-z0-9_]+""")
private val escapedDelimiter = Regex("""\\(['"\\/])""")

internal fun unpackPlayerScript(script: String): String? {
    val (packed, base, count, dictionary) = packedArguments.find(script)?.destructured ?: return null
    val radix = base.toIntOrNull()?.takeIf { it in 2..DIGITS.length } ?: return null
    val symbols = dictionary.split('|')
    if (symbols.size != count.toIntOrNull()) return null

    val code = escapedDelimiter.replace(packed) { it.groupValues[1] }
    val result = StringBuilder()
    var start = 0
    for (word in packedWord.findAll(code)) {
        var index = 0
        for (char in word.value) {
            val digit = DIGITS.indexOf(char)
            if (digit !in 0 until radix) return null
            index = index * radix + digit
            if (index >= symbols.size) return null
        }
        result.append(code, start, word.range.first)
        result.append(symbols[index].ifEmpty { word.value })
        start = word.range.last + 1
        if (result.length + (code.length - start) > 2 * 1024 * 1024) return null
    }
    return result.append(code, start, code.length).toString()
}
