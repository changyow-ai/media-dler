package com.changyow.mediadler.data.post

private val markdownPrefix = Regex("""^(?:#{1,6}|>|[-*+]|\d+\.)[ \t]+|^(?:---|```.*)$""", RegexOption.MULTILINE)
private val markdownLink = Regex("""(!?)\[([^\[\]]*)]\((?:<[^>]*>|[^()]*+(?:\([^()]*+\)[^()]*+)*+)\)""")
private val markdownDefinition = Regex("""^[ \t]{0,3}\[[^\]\n]+]:[ \t]*(?:\r?\n[ \t]*)?\S+[^\r\n]*""", RegexOption.MULTILINE)
private val markdownReference = Regex("""(!?)\[([^\[\]\n]*)]\[[^\]\n]*]""")
private val markdownEmphasis = Regex("""(\*\*|__|~~|`|\*)(.+?)\1""")

internal fun String.articleText(preserveOffsets: Boolean = false): String {
    fun visible(match: MatchResult, content: MatchGroup? = null): String {
        if (!preserveOffsets) return content?.value.orEmpty()
        if (content == null) return " ".repeat(match.value.length)
        return " ".repeat(content.range.first - match.range.first) + content.value +
            " ".repeat(match.range.last - content.range.last)
    }
    fun caption(match: MatchResult) = visible(match, match.groups[2].takeIf { match.groupValues[1].isEmpty() })
    val body = replace(markdownDefinition) { visible(it) }.replace(markdownLink, ::caption).replace(markdownReference, ::caption)
    val text = if ('<' in body) postHtmlText(body) else body
    return text.replace(markdownPrefix) { visible(it) }.replace(markdownEmphasis) { visible(it, it.groups[2]) }
}

private val resourceLink = Regex("""(?:https?://|content://|file://|data:[\w.+-]+/)[^\s]+""", RegexOption.IGNORE_CASE)

internal fun String.postAnalysisText() = articleText().replace(resourceLink, "").trim()
