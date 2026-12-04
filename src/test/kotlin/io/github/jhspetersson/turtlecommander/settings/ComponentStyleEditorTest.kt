package io.github.jhspetersson.turtlecommander.settings

import org.junit.Assert.*
import org.junit.Test

class ComponentStyleEditorTest {

    @Test
    fun `default style round-trips as default after apply`() {
        val editor = ComponentStyleEditor("x", ComponentStyle())
        val out = ComponentStyle()
        editor.applyTo(out)
        assertEquals(0, out.fontSize)
        assertEquals("", out.fontFamily)
        assertTrue(out.isDefault())
        assertFalse(editor.isModified(ComponentStyle()))
    }

    @Test
    fun `explicit size is preserved`() {
        val editor = ComponentStyleEditor("x", ComponentStyle().apply { fontSize = 13 })
        val out = ComponentStyle()
        editor.applyTo(out)
        assertEquals(13, out.fontSize)
        assertFalse(out.isDefault())
    }

    @Test
    fun `reset to empty style shows default size`() {
        val editor = ComponentStyleEditor("x", ComponentStyle().apply { fontSize = 20 })
        editor.resetFrom(ComponentStyle())
        val out = ComponentStyle()
        editor.applyTo(out)
        assertEquals(0, out.fontSize)
    }

    @Test
    fun `a saved size outside the offered range does not make the editor modified`() {
        for (size in listOf(4, 72, -3)) {
            val saved = ComponentStyle().apply { fontSize = size }
            val editor = ComponentStyleEditor("x", saved)

            assertFalse("size $size", editor.isModified(saved))
        }
    }

    @Test
    fun `changing a size that was outside the offered range is still a modification`() {
        val saved = ComponentStyle().apply { fontSize = 72 }
        val editor = ComponentStyleEditor("x", saved)

        editor.sizeSpinner.value = 20

        assertTrue(editor.isModified(saved))
    }
}
