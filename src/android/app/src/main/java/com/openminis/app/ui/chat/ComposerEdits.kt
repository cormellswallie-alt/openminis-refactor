package com.openminis.app.ui.chat

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue

/** Paste can be requested while the keyboard is closed or another pane owns focus. */
internal fun insertClipboardText(
    draft: String,
    editor: TextFieldValue,
    pasted: String,
): TextFieldValue {
    val selection = if (editor.text == draft) editor.selection else TextRange(draft.length)
    val start = selection.min
    return TextFieldValue(
        text = draft.replaceRange(start, selection.max, pasted),
        selection = TextRange(start + pasted.length),
    )
}

internal fun ChatViewModel.commitComposerEdit(
    previous: TextFieldValue,
    next: TextFieldValue,
    updateField: (TextFieldValue) -> Unit,
) {
    val value = foldLongPasteIfNeeded(previous, next) { pasted ->
        if (pasted.length > PASTE_AS_FILE_THRESHOLD && stashPastedTextAsFile(pasted) != null) ""
        else stashPastedText(pasted)
    }
    updateField(value)
    if (inputText.value != value.text) {
        setInputText(value.text)
        updateSlashMenuState(value.text)
    }
    updateMentionMenuState(text = value.text, caret = value.selection.end)
}
