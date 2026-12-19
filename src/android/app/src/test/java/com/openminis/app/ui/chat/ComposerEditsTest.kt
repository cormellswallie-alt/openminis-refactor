package com.openminis.app.ui.chat

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import org.junit.Assert.*
import org.junit.Test

class ComposerEditsTest {
    @Test fun pasteWhenUnfocusedPreservesExistingDraft() {
        val value = insertClipboardText("新草稿", TextFieldValue("旧的", TextRange(1)), "🌏")
        assertEquals("新草稿🌏", value.text)
        assertEquals(TextRange(value.text.length), value.selection)
    }

    @Test fun pasteReplacesReversedSelectionAndClearsComposition() {
        val old = TextFieldValue("abcde", TextRange(4,1), TextRange(1,4))
        val value = insertClipboardText(old.text, old, "中文\n🌏")
        assertEquals("a中文\n🌏e", value.text)
        assertEquals(TextRange(6), value.selection)
        assertNull(value.composition)
    }

    @Test fun successivePastesCanStartImmediatelyAfterSending() {
        val first = insertClipboardText("", TextFieldValue("sent"), "next")
        val second = insertClipboardText(first.text, first, " draft")
        assertEquals("next draft", second.text)
        assertEquals(TextRange(10), second.selection)
    }

    @Test fun largeClipboardItemUsesExistingPasteFolding() {
        val base = TextFieldValue("ab",TextRange(1))
        val body = "长文本\n".repeat(2000)
        val value = foldLongPasteIfNeeded(base,insertClipboardText("ab",base,body)) { assertEquals(body,it); "[paste]" }
        assertEquals("a[paste]b", value.text)
    }
}
