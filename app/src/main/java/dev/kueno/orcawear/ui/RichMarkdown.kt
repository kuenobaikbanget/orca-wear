package dev.kueno.orcawear.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import dev.kueno.orcawear.ui.theme.OrcaColors

/**
 * Lightweight zero-dependency markdown renderer for bot bubbles on Wear OS.
 *
 * Supported subset (deliberately small — this runs on every bot message):
 * - `**bold**` / `__bold__`
 * - `*italic*` / `_italic_` (underscore variants require word boundaries, so
 *   snake_case identifiers like `foo_bar_baz` are never italicized)
 * - `` `inline code` ``
 * - fenced code blocks (```lang ... ```) — fence lines are dropped, the inner
 *   block is rendered monospaced with a subtle background
 * - bullet lines (`- item`, `* item`) normalized to `• item`
 *
 * Unbalanced or malformed markers are emitted literally; no text is ever
 * dropped and nothing throws.
 */

private val BoldSpan = SpanStyle(
    fontWeight = FontWeight.Bold,
    color = OrcaColors.TextPrimary
)

private val ItalicSpan = SpanStyle(fontStyle = FontStyle.Italic)

private val InlineCodeSpan = SpanStyle(
    fontFamily = FontFamily.Monospace,
    color = Color(0xFF7DD3FC),
    background = Color(0xFF1F1F24)
)

private val CodeBlockSpan = SpanStyle(
    fontFamily = FontFamily.Monospace,
    fontSize = 11.5.sp,
    color = Color(0xFFE4E4E7),
    background = Color(0xFF18181D)
)

private fun isWordChar(c: Char): Boolean = c.isLetterOrDigit() || c == '_'

/** True when the text contains anything the renderer would transform. */
private fun hasMarkdownMarkers(text: String): Boolean {
    for (c in text) {
        if (c == '*' || c == '_' || c == '`') return true
    }
    return text.lineSequence().any { it.startsWith("- ") || it.startsWith("• ") }
}

/**
 * Parses the supported markdown subset into an [AnnotatedString].
 * Fast-path: text without any markers is returned wrapped as-is.
 */
fun parseWatchMarkdown(text: String): AnnotatedString {
    if (!hasMarkdownMarkers(text)) return AnnotatedString(text)

    val lines = text.split('\n')
    val builder = AnnotatedString.Builder(text.length)
    var inCodeBlock = false
    var codeRunStart = -1
    var codeRunEnd = -1
    var firstLine = true

    fun closeCodeRun() {
        if (codeRunStart >= 0 && codeRunEnd > codeRunStart) {
            builder.addStyle(CodeBlockSpan, codeRunStart, codeRunEnd)
        }
        codeRunStart = -1
        codeRunEnd = -1
    }

    for (rawLine in lines) {
        val trimmed = rawLine.trimStart()
        if (trimmed.startsWith("```")) {
            // Fence line: drop it entirely, toggle code-block mode.
            if (inCodeBlock) closeCodeRun()
            inCodeBlock = !inCodeBlock
            continue
        }

        if (!firstLine) builder.append('\n')
        firstLine = false

        if (inCodeBlock) {
            if (codeRunStart < 0) codeRunStart = builder.length
            builder.append(rawLine)
            codeRunEnd = builder.length
        } else {
            closeCodeRun()
            appendInline(builder, normalizeBullet(rawLine))
        }
    }
    closeCodeRun()
    return builder.toAnnotatedString()
}

/** Converts a leading `- `/`* ` bullet marker into `• `; other lines pass through. */
private fun normalizeBullet(line: String): String {
    return when {
        line.startsWith("- ") -> "• " + line.substring(2)
        line.startsWith("* ") -> "• " + line.substring(2)
        else -> line
    }
}

/**
 * Appends [text] to [builder], resolving inline markers (bold / italic / inline
 * code). Unbalanced markers are appended literally.
 */
private fun appendInline(builder: AnnotatedString.Builder, text: String) {
    val n = text.length
    var i = 0
    while (i < n) {
        val c = text[i]
        when {
            c == '`' -> {
                val close = text.indexOf('`', i + 1)
                if (close > i + 1) {
                    val start = builder.length
                    builder.append(text, i + 1, close)
                    builder.addStyle(InlineCodeSpan, start, builder.length)
                    i = close + 1
                } else {
                    builder.append(c)
                    i++
                }
            }

            c == '*' && i + 1 < n && text[i + 1] == '*' -> {
                if (isValidOpener(text, i, markerLen = 2, requireBoundary = false)) {
                    val close = findClosingDouble(text, i + 2, '*', requireBoundary = false)
                    if (close >= 0) {
                        val start = builder.length
                        appendInline(builder, text.substring(i + 2, close))
                        builder.addStyle(BoldSpan, start, builder.length)
                        i = close + 2
                        continue
                    }
                }
                builder.append("**")
                i += 2
            }

            c == '_' && i + 1 < n && text[i + 1] == '_' -> {
                if (isValidOpener(text, i, markerLen = 2, requireBoundary = true)) {
                    val close = findClosingDouble(text, i + 2, '_', requireBoundary = true)
                    if (close >= 0) {
                        val start = builder.length
                        appendInline(builder, text.substring(i + 2, close))
                        builder.addStyle(BoldSpan, start, builder.length)
                        i = close + 2
                        continue
                    }
                }
                builder.append("__")
                i += 2
            }

            c == '*' || c == '_' -> {
                val requireBoundary = c == '_'
                if (isValidOpener(text, i, markerLen = 1, requireBoundary = requireBoundary)) {
                    val close = findClosingSingle(text, i + 1, c, requireBoundary)
                    if (close >= 0) {
                        val start = builder.length
                        appendInline(builder, text.substring(i + 1, close))
                        builder.addStyle(ItalicSpan, start, builder.length)
                        i = close + 1
                        continue
                    }
                }
                builder.append(c)
                i++
            }

            else -> {
                builder.append(c)
                i++
            }
        }
    }
}

/**
 * Opening-marker flanking rules: the content must start with a non-whitespace
 * char, and underscore markers additionally must not sit inside a word (this is
 * what keeps `foo_bar_baz` / `foo__bar__baz` literal).
 */
private fun isValidOpener(text: String, index: Int, markerLen: Int, requireBoundary: Boolean): Boolean {
    val contentStart = index + markerLen
    if (contentStart >= text.length) return false
    if (text[contentStart].isWhitespace()) return false
    if (requireBoundary && index > 0 && isWordChar(text[index - 1])) return false
    return true
}

/** Finds a closing `**`/`__` at or after [from]; content must be non-empty and
 * end on a non-whitespace char. Underscore closers must not be intraword. */
private fun findClosingDouble(text: String, from: Int, marker: Char, requireBoundary: Boolean): Int {
    val pair = "$marker$marker"
    var j = text.indexOf(pair, from)
    while (j >= 0) {
        val contentNonEmpty = j > from
        val prevOk = !text[j - 1].isWhitespace()
        val nextOk = !requireBoundary || j + 2 >= text.length || !isWordChar(text[j + 2])
        if (contentNonEmpty && prevOk && nextOk) return j
        j = text.indexOf(pair, j + 1)
    }
    return -1
}

/** Finds a closing single `*`/`_` at or after [from] with the same flanking rules. */
private fun findClosingSingle(text: String, from: Int, marker: Char, requireBoundary: Boolean): Int {
    var j = text.indexOf(marker, from)
    while (j >= 0) {
        val contentNonEmpty = j > from
        val prevOk = !text[j - 1].isWhitespace()
        val nextOk = !requireBoundary || j + 1 >= text.length || !isWordChar(text[j + 1])
        if (contentNonEmpty && prevOk && nextOk) return j
        j = text.indexOf(marker, j + 1)
    }
    return -1
}

/**
 * Strips markdown syntax so the result is safe to hand to Text-to-Speech:
 * fence lines are dropped (code content is kept), bullet markers removed, and
 * inline markers removed while keeping their inner text. Snake_case
 * identifiers keep their underscores. Whitespace is normalized per line and
 * blank lines are collapsed.
 */
fun stripMarkdownForSpeech(text: String): String {
    if (!hasMarkdownMarkers(text)) return text

    val out = StringBuilder(text.length)
    var inCodeBlock = false
    var firstLine = true

    for (rawLine in text.split('\n')) {
        if (rawLine.trimStart().startsWith("```")) {
            inCodeBlock = !inCodeBlock
            continue
        }
        val spoken = if (inCodeBlock) {
            rawLine.trim()
        } else {
            stripInlineMarkers(normalizeBulletForSpeech(rawLine)).trim()
        }
        if (spoken.isEmpty()) continue
        if (!firstLine) out.append('\n')
        out.append(spoken)
        firstLine = false
    }
    return out.toString()
}

private fun normalizeBulletForSpeech(line: String): String {
    return when {
        line.startsWith("- ") -> line.substring(2)
        line.startsWith("* ") -> line.substring(2)
        line.startsWith("• ") -> line.substring(2)
        else -> line
    }
}

/**
 * Removes inline markers from a single line, keeping inner text. Stray `*`
 * and backticks are dropped; underscores that cannot open a marker (intraword,
 * e.g. snake_case) are kept so identifiers still read naturally.
 */
private fun stripInlineMarkers(text: String): String {
    val n = text.length
    val out = StringBuilder(n)
    var i = 0
    while (i < n) {
        val c = text[i]
        when {
            c == '`' -> {
                val close = text.indexOf('`', i + 1)
                if (close > i + 1) {
                    out.append(text, i + 1, close)
                    i = close + 1
                } else {
                    i++ // drop stray backtick
                }
            }

            c == '*' && i + 1 < n && text[i + 1] == '*' -> {
                if (isValidOpener(text, i, markerLen = 2, requireBoundary = false)) {
                    val close = findClosingDouble(text, i + 2, '*', requireBoundary = false)
                    if (close >= 0) {
                        out.append(stripInlineMarkers(text.substring(i + 2, close)))
                        i = close + 2
                        continue
                    }
                }
                i += 2 // drop unbalanced **
            }

            c == '_' && i + 1 < n && text[i + 1] == '_' -> {
                if (isValidOpener(text, i, markerLen = 2, requireBoundary = true)) {
                    val close = findClosingDouble(text, i + 2, '_', requireBoundary = true)
                    if (close >= 0) {
                        out.append(stripInlineMarkers(text.substring(i + 2, close)))
                        i = close + 2
                        continue
                    }
                    i += 2 // valid opener but unbalanced: drop the markers
                } else {
                    out.append("__") // intraword: keep (identifier)
                    i += 2
                }
            }

            c == '*' || c == '_' -> {
                val requireBoundary = c == '_'
                if (isValidOpener(text, i, markerLen = 1, requireBoundary = requireBoundary)) {
                    val close = findClosingSingle(text, i + 1, c, requireBoundary)
                    if (close >= 0) {
                        out.append(stripInlineMarkers(text.substring(i + 1, close)))
                        i = close + 1
                        continue
                    }
                    i++ // valid opener but unbalanced: drop the marker
                } else if (c == '_') {
                    out.append(c) // cannot open a marker (snake_case): keep
                    i++
                } else {
                    i++ // stray '*': drop
                }
            }

            else -> {
                out.append(c)
                i++
            }
        }
    }
    return out.toString()
}
