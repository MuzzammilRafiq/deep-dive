package com.deep.dive.overlay

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.text.input.TextFieldValue

/** What the user types on the floating panel; it starts empty on every run and keeps a refused instruction. */
internal class PanelDraft {
    var value by mutableStateOf(TextFieldValue())

    fun submit(send: (String) -> Boolean): Boolean {
        if (value.text.isBlank() || !send(value.text)) return false
        value = TextFieldValue()
        return true
    }
}
