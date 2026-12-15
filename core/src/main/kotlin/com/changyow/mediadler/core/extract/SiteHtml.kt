package com.changyow.mediadler.core.extract

import java.net.URI

open class SitePageException(message: String, cause: Throwable? = null) : IllegalStateException(message, cause)

internal inline fun checkPage(condition: Boolean, message: () -> String) {
    if (!condition) throw SitePageException(message())
}

private val attributes = Regex("""([\w:-]+)\s*=\s*(?:"([^"]*)"|'([^']*)')""")

internal fun htmlAttributes(value: String): Map<String, String> = attributes.findAll(value).associate {
    it.groupValues[1].lowercase() to htmlText(it.groupValues[2].ifEmpty { it.groupValues[3] })
}

internal fun resolveHttpUrl(base: String, value: String): String? = runCatching { URI(base).resolve(value) }.getOrNull()?.takeIf {
    it.scheme in setOf("https", "http") && it.host != null && it.rawUserInfo == null
}?.toString()

internal fun htmlText(value: String): String = value.replace(Regex("<[^>]*>"), "").replace(Regex("""&#(x[0-9a-fA-F]+|\d+);""")) {
    val n = it.groupValues[1]
    val code = if (n.startsWith('x')) n.substring(1).toIntOrNull(16) else n.toIntOrNull()
    code?.takeIf(Character::isValidCodePoint)?.let { c -> String(Character.toChars(c)) } ?: it.value
}.replace("&quot;", "\"").replace("&#39;", "'").replace("&apos;", "'")
    .replace("&lt;", "<").replace("&gt;", ">").replace("&nbsp;", " ").replace("&amp;", "&").trim()
