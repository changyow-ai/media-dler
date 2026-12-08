package com.changyow.mediadler.data.post

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

private val attributePattern = Regex("""([^\s=<>/]+)(?:\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s>]+)))?""")
private val metaTag = Regex("""<meta\b(?:"[^"]*"|'[^']*'|[^'">])*>""", RegexOption.IGNORE_CASE)
private val scriptTag = Regex("""(<script\b(?:"[^"]*"|'[^']*'|[^'">])*>)\s*(.*?)</script\s*>""",
    setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
)
private val entity = Regex("""&(#(?:[xX][a-fA-F0-9]+|[0-9]+)|[A-Za-z][A-Za-z0-9]+);""")
private val namedEntities = mapOf(
    "amp" to "&", "lt" to "<", "gt" to ">", "quot" to "\"", "apos" to "'", "nbsp" to " ",
    "mdash" to "—", "ndash" to "–", "lsquo" to "‘", "rsquo" to "’", "ldquo" to "“", "rdquo" to "”",
    "hellip" to "…", "copy" to "©", "reg" to "®", "trade" to "™", "middot" to "·",
)
private val htmlTag = Regex("""</?[a-z][a-z0-9:-]*\b(?:"[^"]*"|'[^']*'|[^'">])*>""", RegexOption.IGNORE_CASE)
private val tagName = Regex("""^<(/?[a-z][a-z0-9:-]*)""", RegexOption.IGNORE_CASE)

internal fun postHtmlAttributes(tag: String): Map<String, String> = attributePattern.findAll(tag.drop(1).dropLast(1))
    .drop(1)
    .associate { match ->
        match.groupValues[1].lowercase() to unescapePostHtml(
            (2..4).firstNotNullOfOrNull { match.groups[it]?.value }.orEmpty(),
        )
    }

internal fun postHtmlMetadata(html: String): Map<String, String> = buildMap {
    for (tag in metaTag.findAll(html)) {
        val attributes = postHtmlAttributes(tag.value)
        val name = (attributes["property"] ?: attributes["name"])?.lowercase() ?: continue
        attributes["content"]?.takeIf(String::isNotBlank)?.let { if (name !in this) put(name, it) }
    }
}

internal fun postJsonScripts(html: String): Sequence<JsonObject> = scriptTag.findAll(html).mapNotNull { script ->
    val attributes = postHtmlAttributes(script.groupValues[1])
    val type = attributes["type"]?.lowercase()
    if (type == "application/json" || type == "application/ld+json" || type == null && "data-sjs" in attributes) {
        runCatching { Json.parseToJsonElement(script.groupValues[2]) as? JsonObject }.getOrNull()
    } else null
}

internal fun unescapePostHtml(text: String): String = entity.replace(text) { match ->
    val value = match.groupValues[1]
    when {
        value.startsWith("#x", ignoreCase = true) -> htmlCodePoint(value.drop(2).toIntOrNull(16))
        value.startsWith('#') -> htmlCodePoint(value.drop(1).toIntOrNull())
        else -> namedEntities[value.lowercase()]
    } ?: match.value
}

private fun htmlCodePoint(value: Int?): String? = value
    ?.takeIf { Character.isValidCodePoint(it) && it != 0 && it !in 0xd800..0xdfff }
    ?.let { String(Character.toChars(it)) }

internal fun postHtmlElements(html: String, name: String): Sequence<MatchResult> =
    Regex("""<${Regex.escape(name)}(?=\s|/?>)(?:"[^"]*"|'[^']*'|[^'">])*>""", RegexOption.IGNORE_CASE)
        .findAll(html)

/** Return the selected element's body without collecting sibling comments or related posts. */
internal fun postHtmlElementBody(html: String, openingTag: MatchResult): String? {
    val name = Regex("""^<([\w-]+)""").find(openingTag.value)?.groupValues?.get(1) ?: return null
    val matchingTag = Regex("""</?${Regex.escape(name)}(?=\s|/?>)(?:"[^"]*"|'[^']*'|[^'">])*>""", RegexOption.IGNORE_CASE)
    val bodyStart = openingTag.range.last + 1
    var depth = 1
    for (tag in matchingTag.findAll(html, bodyStart)) {
        if (tag.value.startsWith("</")) {
            depth--
            if (depth == 0) return html.substring(bodyStart, tag.range.first)
        } else if (!tag.value.endsWith("/>")) {
            depth++
        }
    }
    return null
}

internal fun postHtmlText(html: String): String = unescapePostHtml(htmlTag.replace(html) { match ->
    when (tagName.find(match.value)?.groupValues?.get(1)?.lowercase()) {
        "br", "/li" -> "\n"
        "/p", "/div", "/blockquote", "/pre" -> "\n\n"
        else -> ""
    }
}).replace(Regex("""[\t ]*\n[\t ]*"""), "\n")
    .replace(Regex("""\n{3,}"""), "\n\n")
    .trim()
