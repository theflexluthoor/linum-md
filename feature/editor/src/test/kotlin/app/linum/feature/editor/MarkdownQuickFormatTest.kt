package app.linum.feature.editor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MarkdownQuickFormatTest {

    private fun applyAndVerify(
        initial: String,
        selStart: Int,
        selEnd: Int,
        action: MarkdownFormatAction
    ): Pair<String, Pair<Int, Int>> {
        val edit = MarkdownQuickFormat.apply(initial, selStart, selEnd, action)
        assertTrue(edit.replaceStartUtf16 in 0..initial.length)
        assertTrue(edit.replaceEndUtf16 in edit.replaceStartUtf16..initial.length)
        val updated = buildString {
            append(initial, 0, edit.replaceStartUtf16)
            append(edit.replacement)
            append(initial, edit.replaceEndUtf16, initial.length)
        }
        assertTrue(edit.newSelectionStartUtf16 in 0..updated.length)
        assertTrue(edit.newSelectionEndUtf16 in edit.newSelectionStartUtf16..updated.length)
        return updated to (edit.newSelectionStartUtf16 to edit.newSelectionEndUtf16)
    }

    @Test
    fun headingCyclesLevelsCleanlyAndPreservesCrlfAndCaret() {
        var (text, sel) = applyAndVerify("Привет мир", 6, 6, MarkdownFormatAction.HEADING)
        assertEquals("# Привет мир", text)
        assertEquals(8 to 8, sel)

        val h2 = applyAndVerify(text, sel.first, sel.second, MarkdownFormatAction.HEADING)
        text = h2.first
        sel = h2.second
        assertEquals("## Привет мир", text)
        assertEquals(9 to 9, sel)

        val h3 = applyAndVerify(text, sel.first, sel.second, MarkdownFormatAction.HEADING)
        text = h3.first
        sel = h3.second
        assertEquals("### Привет мир", text)
        assertEquals(10 to 10, sel)

        // Fourth tap strips heading back to plain text.
        val plain = applyAndVerify(text, sel.first, sel.second, MarkdownFormatAction.HEADING)
        assertEquals("Привет мир", plain.first)
        assertEquals(6 to 6, plain.second)

        // Existing H5 clears back to plain text cleanly; CRLF is preserved and selection excludes '\r'.
        val fromH5 = applyAndVerify("##### Deep\r\nNext", 0, 10, MarkdownFormatAction.HEADING)
        assertEquals("Deep\r\nNext", fromH5.first)
        assertEquals(0 to 4, fromH5.second)
    }

    @Test
    fun boldAndItalicInteractWithoutCorruptingCombinedOrMultiSpanSelections() {
        // Collapsed caret inserts empty pair and unwraps on second tap.
        val boldEmpty = applyAndVerify("Hello ", 6, 6, MarkdownFormatAction.BOLD)
        assertEquals("Hello ****", boldEmpty.first)
        assertEquals(8 to 8, boldEmpty.second)
        val boldUnwrapEmpty = applyAndVerify(boldEmpty.first, 8, 8, MarkdownFormatAction.BOLD)
        assertEquals("Hello ", boldUnwrapEmpty.first)
        assertEquals(6 to 6, boldUnwrapEmpty.second)

        // Selecting word with trailing space keeps space outside delimiters for valid CommonMark.
        val spacePadded = applyAndVerify("hello world", 0, 6, MarkdownFormatAction.BOLD)
        assertEquals("**hello** world", spacePadded.first)
        assertEquals(2 to 7, spacePadded.second)

        // Applying Italic inside **hello** wraps to ***hello*** instead of stripping **!
        val boldItalic = applyAndVerify(spacePadded.first, 2, 7, MarkdownFormatAction.ITALIC)
        assertEquals("***hello*** world", boldItalic.first)
        assertEquals(3 to 8, boldItalic.second)

        // Tapping Italic again removes only 1 star on each side -> **hello**.
        val backToBold = applyAndVerify(boldItalic.first, 3, 8, MarkdownFormatAction.ITALIC)
        assertEquals("**hello** world", backToBold.first)
        assertEquals(2 to 7, backToBold.second)

        // Selecting **world** INCLUDING markers and tapping Italic wraps to ***world***.
        val italicAroundBoldWithMarkers = applyAndVerify("Hello **world**", 6, 15, MarkdownFormatAction.ITALIC)
        assertEquals("Hello ***world***", italicAroundBoldWithMarkers.first)

        // Selecting **world** INCLUDING markers and tapping Bold unwraps cleanly.
        val unwrapBoldWithMarkers = applyAndVerify("Hello **world**", 6, 15, MarkdownFormatAction.BOLD)
        assertEquals("Hello world", unwrapBoldWithMarkers.first)
        assertEquals(6 to 11, unwrapBoldWithMarkers.second)

        // Selecting two separate spans must NOT corrupt them by stripping only outermost delimiters.
        val twoBold = "**a** and **b**"
        assertEquals(
            "****a** and **b****",
            applyAndVerify(twoBold, 0, twoBold.length, MarkdownFormatAction.BOLD).first
        )
        val twoItalic = "*a* and *b*"
        assertEquals(
            "**a* and *b**",
            applyAndVerify(twoItalic, 0, twoItalic.length, MarkdownFormatAction.ITALIC).first
        )

        // Single span with nested other emphasis still unwraps cleanly.
        assertEquals("a *b* c", applyAndVerify("**a *b* c**", 0, 11, MarkdownFormatAction.BOLD).first)
        assertEquals("a **b** c", applyAndVerify("*a **b** c*", 0, 11, MarkdownFormatAction.ITALIC).first)

        // Collapsed Italic inside **|** inserts inner * -> ***|*** and toggles cleanly back to **|**.
        val collapsedItalicInBold = applyAndVerify("****", 2, 2, MarkdownFormatAction.ITALIC)
        assertEquals("******", collapsedItalicInBold.first)
        assertEquals(3 to 3, collapsedItalicInBold.second)
        val collapsedItalicOff = applyAndVerify(collapsedItalicInBold.first, 3, 3, MarkdownFormatAction.ITALIC)
        assertEquals("****", collapsedItalicOff.first)
        assertEquals(2 to 2, collapsedItalicOff.second)
    }

    @Test
    fun listsCheckboxesAndBlockquotesHandleMultiLineCrlfAndNestedQuotes() {
        // Multi-line selection skips blank lines and toggles cleanly.
        val doc = "First\n\nSecond"
        val bulleted = applyAndVerify(doc, 0, doc.length, MarkdownFormatAction.BULLET_LIST)
        assertEquals("- First\n\n- Second", bulleted.first)

        // Tapping bullet again removes bullets cleanly.
        val unbulleted = applyAndVerify(bulleted.first, 0, bulleted.first.length, MarkdownFormatAction.BULLET_LIST)
        assertEquals(doc, unbulleted.first)

        // Upgrading bullet & ordered items to task list preserves indentation.
        val mixed = "  - Alpha\n  2. Beta"
        val tasks = applyAndVerify(mixed, 0, mixed.length, MarkdownFormatAction.TASK_LIST)
        assertEquals("  - [ ] Alpha\n  - [ ] Beta", tasks.first)

        // Tapping task again strips checkboxes back to plain text.
        val stripped = applyAndVerify(tasks.first, 0, tasks.first.length, MarkdownFormatAction.TASK_LIST)
        assertEquals("  Alpha\n  Beta", stripped.first)

        // Converting a checked task to bullet list drops [x] cleanly.
        val fromChecked = applyAndVerify("- [x] Done", 4, 4, MarkdownFormatAction.BULLET_LIST)
        assertEquals("- Done", fromChecked.first)

        // Blockquote toggles cleanly on single, multi-line, and nested quote lines.
        val quoted = applyAndVerify("Line 1\nLine 2", 0, 13, MarkdownFormatAction.BLOCKQUOTE)
        assertEquals("> Line 1\n> Line 2", quoted.first)
        val unquoted = applyAndVerify(quoted.first, 0, quoted.first.length, MarkdownFormatAction.BLOCKQUOTE)
        assertEquals("Line 1\nLine 2", unquoted.first)

        val nestedUnquote = applyAndVerify("> > Nested", 4, 4, MarkdownFormatAction.BLOCKQUOTE)
        assertEquals("> Nested", nestedUnquote.first)

        // CRLF selection after bullet list excludes '\r' so a follow-up Bold never splits \r\n!
        val crlf = "Hello\r\nWorld"
        val crlfBullet = applyAndVerify(crlf, 0, 5, MarkdownFormatAction.BULLET_LIST)
        assertEquals("- Hello\r\nWorld", crlfBullet.first)
        assertEquals(0 to 7, crlfBullet.second)
        val crlfBoldAfter = applyAndVerify(
            crlfBullet.first,
            crlfBullet.second.first,
            crlfBullet.second.second,
            MarkdownFormatAction.BOLD
        )
        assertEquals("**- Hello**\r\nWorld", crlfBoldAfter.first)

        // Selection ending right after trailing newline must not mutate the next line.
        val lineWithNl = "Alpha\nBeta"
        val onlyAlpha = applyAndVerify(lineWithNl, 0, 6, MarkdownFormatAction.BULLET_LIST)
        assertEquals("- Alpha\nBeta", onlyAlpha.first)
    }

    @Test
    fun linkAndCodeHandleDoubleTapCrlfLanguagesAndMultiSpanSelections() {
        // Empty selection link places caret inside [].
        val emptyLink = applyAndVerify("See ", 4, 4, MarkdownFormatAction.LINK)
        assertEquals("See [](https://)", emptyLink.first)
        assertEquals(5 to 5, emptyLink.second)

        // Selected label highlights https:// placeholder; immediate 2nd tap is a safe no-op.
        val labeledLink = applyAndVerify("Visit Linum now", 6, 11, MarkdownFormatAction.LINK)
        assertEquals("Visit [Linum](https://) now", labeledLink.first)
        assertEquals("https://", labeledLink.first.substring(labeledLink.second.first, labeledLink.second.second))
        val secondLinkTap = applyAndVerify(
            labeledLink.first,
            labeledLink.second.first,
            labeledLink.second.second,
            MarkdownFormatAction.LINK
        )
        assertEquals(labeledLink.first, secondLinkTap.first)
        assertEquals(labeledLink.second, secondLinkTap.second)

        // Selected URL with surrounding spaces preserves outer spaces.
        val spacedUrl = applyAndVerify("see https://linum.app now", 3, 22, MarkdownFormatAction.LINK)
        assertEquals("see [](https://linum.app) now", spacedUrl.first)
        assertEquals(5 to 5, spacedUrl.second)

        // Inline code toggles cleanly and never corrupts two separate code spans.
        val emptyCode = applyAndVerify("x", 1, 1, MarkdownFormatAction.CODE)
        assertEquals("x``", emptyCode.first)
        assertEquals("x", applyAndVerify(emptyCode.first, 2, 2, MarkdownFormatAction.CODE).first)

        val inlineCode = applyAndVerify("run cargo test", 4, 14, MarkdownFormatAction.CODE)
        assertEquals("run `cargo test`", inlineCode.first)
        assertEquals("run cargo test", applyAndVerify(inlineCode.first, 5, 15, MarkdownFormatAction.CODE).first)

        val twoCodeSpans = "`a` and `b`"
        assertEquals(
            "``a` and `b``",
            applyAndVerify(twoCodeSpans, 0, twoCodeSpans.length, MarkdownFormatAction.CODE).first
        )

        // Multi-line CODE toggles cleanly on IMMEDIATE 2nd tap using returned inner selection!
        val multi = "fn main() {\n    println!();\n}"
        val fenced = applyAndVerify(multi, 0, multi.length, MarkdownFormatAction.CODE)
        assertEquals("```\n$multi\n```", fenced.first)
        val unfencedByReturnedSel = applyAndVerify(
            fenced.first,
            fenced.second.first,
            fenced.second.second,
            MarkdownFormatAction.CODE
        )
        assertEquals(multi, unfencedByReturnedSel.first)
        assertEquals(0 to multi.length, unfencedByReturnedSel.second)

        // Language-tagged fenced block unwraps cleanly (both full selection and inner selection).
        val kotlinFence = "```kotlin\nval x = 1\nval y = 2\n```"
        assertEquals(
            "val x = 1\nval y = 2",
            applyAndVerify(kotlinFence, 0, kotlinFence.length, MarkdownFormatAction.CODE).first
        )
        assertEquals(
            "val x = 1\nval y = 2",
            applyAndVerify(kotlinFence, 10, 29, MarkdownFormatAction.CODE).first
        )

        // CRLF multi-line CODE preserves CRLF and does not insert stray \n before \r\n.
        val crlfDoc = "line 1\r\nline 2\r\nline 3"
        val crlfFenced = applyAndVerify(crlfDoc, 0, 14, MarkdownFormatAction.CODE)
        assertEquals("```\r\nline 1\r\nline 2\r\n```\r\nline 3", crlfFenced.first)
        val crlfUnfenced = applyAndVerify(
            crlfFenced.first,
            crlfFenced.second.first,
            crlfFenced.second.second,
            MarkdownFormatAction.CODE
        )
        assertEquals(crlfDoc, crlfUnfenced.first)
    }

    @Test
    fun handlesEmptyDocumentReversedAndOutOfBoundsSelectionsSafely() {
        for (action in MarkdownFormatAction.entries) {
            val (updated, sel) = applyAndVerify("", 0, 0, action)
            assertTrue(updated.isNotEmpty())
            assertTrue(sel.first in 0..updated.length)
            assertTrue(sel.second in sel.first..updated.length)
        }

        // Reversed and out-of-bounds selection indices clamp cleanly without throwing.
        val reversed = applyAndVerify("Hello", 99, -5, MarkdownFormatAction.BOLD)
        assertEquals("**Hello**", reversed.first)
        assertEquals(2 to 7, reversed.second)
    }

    @Test
    fun quickFormatAndTextDiffNeverSplitUtf16SurrogatePairs() {
        // "🌿" is 2 UTF-16 code units at [0, 2). A mid-surrogate offset (1) must snap safely!
        val emoji = "🌿 Лён"
        val snapped = applyAndVerify(emoji, 1, 1, MarkdownFormatAction.BOLD)
        assertEquals("**🌿** Лён", snapped.first)

        // Shared high-surrogate prefix: "🌿" (\uD83C\uDF3F) -> "🌾" (\uD83C\uDF3E) replaces whole char!
        val diffPrefix = EditorTextDiff.computeMinimalDiff("A 🌿 B", "A 🌾 B")
        assertFalse(diffPrefix.isNoOp)
        assertEquals(2, diffPrefix.startUtf16)
        assertEquals(4, diffPrefix.oldEndUtf16)
        assertEquals("🌾", diffPrefix.replacement)

        // Shared low-surrogate suffix: \uD83C\uDF00 vs \uD83D\uDF00 must NOT split surrogate pair at suffix!
        val oldSharedLow = "X\uD83C\uDF00Y"
        val newSharedLow = "X\uD83D\uDF00Y"
        val diffSuffix = EditorTextDiff.computeMinimalDiff(oldSharedLow, newSharedLow)
        assertEquals(1, diffSuffix.startUtf16)
        assertEquals(3, diffSuffix.oldEndUtf16)
        assertEquals("\uD83D\uDF00", diffSuffix.replacement)

        // Identical strings produce a no-op diff.
        assertTrue(EditorTextDiff.computeMinimalDiff("Same text", "Same text").isNoOp)

        // Pure insertion and pure deletion round-trip accurately.
        val ins = EditorTextDiff.computeMinimalDiff("Hello world", "Hello **Linum** world")
        assertEquals(6, ins.startUtf16)
        assertEquals(6, ins.oldEndUtf16)
        assertEquals("**Linum** ", ins.replacement)

        val del = EditorTextDiff.computeMinimalDiff("Hello **Linum** world", "Hello world")
        assertEquals(6, del.startUtf16)
        assertEquals(16, del.oldEndUtf16)
        assertEquals("", del.replacement)
    }
}
