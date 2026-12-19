package io.github.yamichi77.musedroid

import org.junit.Assert.assertEquals
import org.junit.Test

class UiTextTest {
    @Test fun previewKeepsSupplementaryCharactersWhole() {
        val boundary = "あ".repeat(159) + "🌕"
        assertEquals(boundary, (boundary + "続き").preview(160))
        assertEquals("a".repeat(160), "a".repeat(161).preview(160))
        assertEquals("", "🌕".preview(0))
    }

    @Test fun editablePreviewRetainsOneCharacterOfOverflowForReadback() {
        val text = "🌕".repeat(500)
        assertEquals(text, text.preview(501))
        assertEquals(text + "夜", (text + "夜空").preview(501))
        assertEquals(text + "🌕", (text + "🌕🌕").preview(501))
    }
}
