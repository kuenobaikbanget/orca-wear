package dev.kueno.orcawear.ui

import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RichMarkdownTest {

    private fun spansOf(text: String): List<AnnotatedString.Range<SpanStyle>> =
        parseWatchMarkdown(text).spanStyles

    @Test
    fun plainTextFastPath_returnsUnstyledText() {
        val result = parseWatchMarkdown("Hello world, this is plain.")
        assertEquals("Hello world, this is plain.", result.text)
        assertTrue("fast-path must not add spans", result.spanStyles.isEmpty())
    }

    @Test
    fun boldDoubleAsterisk_appliesBoldSpan() {
        val result = parseWatchMarkdown("**hello** world")
        assertEquals("hello world", result.text)
        val bold = result.spanStyles.single { it.item.fontWeight == FontWeight.Bold }
        assertEquals(0, bold.start)
        assertEquals(5, bold.end)
    }

    @Test
    fun boldDoubleUnderscore_appliesBoldSpan() {
        val result = parseWatchMarkdown("__hello__ world")
        assertEquals("hello world", result.text)
        val bold = result.spanStyles.single { it.item.fontWeight == FontWeight.Bold }
        assertEquals(0, bold.start)
        assertEquals(5, bold.end)
    }

    @Test
    fun italicSingleAsterisk_appliesItalicSpan() {
        val result = parseWatchMarkdown("*hi* there")
        assertEquals("hi there", result.text)
        val italic = result.spanStyles.single { it.item.fontStyle == FontStyle.Italic }
        assertEquals(0, italic.start)
        assertEquals(2, italic.end)
    }

    @Test
    fun italicSingleUnderscore_appliesItalicSpan() {
        val result = parseWatchMarkdown("_hi_ there")
        assertEquals("hi there", result.text)
        val italic = result.spanStyles.single { it.item.fontStyle == FontStyle.Italic }
        assertEquals(0, italic.start)
        assertEquals(2, italic.end)
    }

    @Test
    fun snakeCase_isNotItalicized() {
        val result = parseWatchMarkdown("foo_bar_baz")
        assertEquals("foo_bar_baz", result.text)
        assertTrue(
            "snake_case must not produce italic spans",
            result.spanStyles.none { it.item.fontStyle == FontStyle.Italic }
        )
        assertTrue(result.spanStyles.isEmpty())
    }

    @Test
    fun snakeCaseDoubleUnderscore_isNotBold() {
        val result = parseWatchMarkdown("foo__bar__baz")
        assertEquals("foo__bar__baz", result.text)
        assertTrue(result.spanStyles.isEmpty())
    }

    @Test
    fun inlineCode_appliesMonospaceSpan() {
        val result = parseWatchMarkdown("run `adb shell` now")
        assertEquals("run adb shell now", result.text)
        val code = result.spanStyles.single { it.item.fontFamily == FontFamily.Monospace }
        assertEquals(4, code.start)
        assertEquals(13, code.end)
    }

    @Test
    fun fencedCodeBlock_dropsFencesAndStylesInnerBlock() {
        val result = parseWatchMarkdown("```kotlin\nval x = 1\n```")
        assertEquals("val x = 1", result.text)
        val code = result.spanStyles.single { it.item.fontFamily == FontFamily.Monospace }
        assertEquals(0, code.start)
        assertEquals(9, code.end)
        assertEquals(11.5.sp, code.item.fontSize)
    }

    @Test
    fun fencedCodeBlock_preservesSurroundingText() {
        val result = parseWatchMarkdown("before\n```\ncode\n```\nafter")
        assertEquals("before\ncode\nafter", result.text)
        val code = result.spanStyles.single { it.item.fontFamily == FontFamily.Monospace }
        assertEquals(7, code.start)
        assertEquals(11, code.end)
    }

    @Test
    fun unclosedFencedCodeBlock_stylesRestOfText() {
        val result = parseWatchMarkdown("```\ncode line")
        assertEquals("code line", result.text)
        val code = result.spanStyles.single { it.item.fontFamily == FontFamily.Monospace }
        assertEquals(0, code.start)
        assertEquals(9, code.end)
    }

    @Test
    fun bulletLines_areNormalizedToBullets() {
        val result = parseWatchMarkdown("- one\n- two\n* three")
        assertEquals("• one\n• two\n• three", result.text)
    }

    @Test
    fun unbalancedMarkers_areKeptLiterally() {
        assertEquals("a ** b", parseWatchMarkdown("a ** b").text)
        assertEquals("a * b", parseWatchMarkdown("a * b").text)
        assertEquals("a ` b", parseWatchMarkdown("a ` b").text)
        assertEquals("**open", parseWatchMarkdown("**open").text)
        assertEquals("*open", parseWatchMarkdown("*open").text)
        assertEquals("an _open", parseWatchMarkdown("an _open").text)
    }

    @Test
    fun messyUnbalancedMarkers_doNotCrashOrDropContent() {
        val result = parseWatchMarkdown("*a **b `c")
        assertTrue(result.text.contains('a'))
        assertTrue(result.text.contains('b'))
        assertTrue(result.text.contains('c'))
    }

    @Test
    fun nestedBoldItalic_combinesSpans() {
        val result = parseWatchMarkdown("**bold _and italic_**")
        assertEquals("bold and italic", result.text)
        assertTrue(result.spanStyles.any { it.item.fontWeight == FontWeight.Bold })
        assertTrue(result.spanStyles.any { it.item.fontStyle == FontStyle.Italic })
    }

    @Test
    fun stripMarkdownForSpeech_removesInlineMarkers() {
        assertEquals("bold and code", stripMarkdownForSpeech("**bold** and `code`"))
        assertEquals("hi there", stripMarkdownForSpeech("*hi* there"))
        assertEquals("bold move", stripMarkdownForSpeech("__bold__ move"))
    }

    @Test
    fun stripMarkdownForSpeech_removesBulletsAndFences() {
        assertEquals(
            "one\ntwo\nval x = 1",
            stripMarkdownForSpeech("- one\n- two\n```\nval x = 1\n```")
        )
    }

    @Test
    fun stripMarkdownForSpeech_plainTextUnchanged() {
        assertEquals("hello world", stripMarkdownForSpeech("hello world"))
    }

    @Test
    fun stripMarkdownForSpeech_keepsSnakeCaseUnderscores() {
        assertEquals("foo_bar_baz", stripMarkdownForSpeech("foo_bar_baz"))
    }

    @Test
    fun stripMarkdownForSpeech_dropsStrayMarkers() {
        assertEquals("2 3", stripMarkdownForSpeech("2 * 3").replace(Regex(" +"), " ").trim())
        assertEquals("open", stripMarkdownForSpeech("**open"))
    }
}
