package com.changyow.mediadler.data.post

private val markdownPrefix = Regex("""^(?:#{1,6}|>|[-*+]|\d+\.)[ \t]+|^(?:---|```.*)$""", RegexOption.MULTILINE)
private val markdownLink = Regex("""(!?)\[([^\[\]]*)]\((?:<[^>]*>|[^()]*+(?:\([^()]*+\)[^()]*+)*+)\)""")
private val markdownDefinition = Regex("""^[ \t]{0,3}\[[^\]\n]+]:[ \t]*(?:\r?\n[ \t]*)?\S+[^\r\n]*""", RegexOption.MULTILINE)
private val markdownReference = Regex("""(!?)\[([^\[\]\n]*)]\[[^\]\n]*]""")
private val markdownEmphasis = Regex("""(\*\*|__|~~|`|\*)(.+?)\1""")

internal fun String.articleText(): String {
    fun caption(match: MatchResult) = if (match.groupValues[1].isEmpty()) match.groupValues[2] else ""
    val visible = replace(markdownDefinition, "").replace(markdownLink, ::caption).replace(markdownReference, ::caption)
    val text = if ('<' in visible) postHtmlText(visible) else visible
    return text.replace(markdownPrefix, "").replace(markdownEmphasis) { it.groupValues[2] }
}

private val resourceLink = Regex("""(?:https?://|content://|file://|data:[\w.+-]+/)[^\s]+""", RegexOption.IGNORE_CASE)

internal fun String.postAnalysisText() = articleText().replace(resourceLink, "").trim()
