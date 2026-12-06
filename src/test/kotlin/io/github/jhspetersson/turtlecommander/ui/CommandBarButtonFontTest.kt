package io.github.jhspetersson.turtlecommander.ui

import io.github.jhspetersson.turtlecommander.settings.ComponentStyle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.awt.Font
import javax.swing.JButton
import javax.swing.JPanel

class CommandBarButtonFontTest {

    private val defaultFont = Font(Font.SERIF, Font.PLAIN, 17)

    private fun styledButton(style: ComponentStyle): JButton {
        val button = JButton("F5 Copy").apply { font = defaultFont }
        val bar = JPanel().apply { add(button) }
        FileManagerToolWindowFactory().applyCommandBarStyle(bar, ComponentStyle(), style)
        return button
    }

    @Test
    fun `a style that only makes buttons bold keeps their family and size`() {
        val button = styledButton(ComponentStyle().apply { fontStyle = Font.BOLD })

        assertEquals(defaultFont.family, button.font.family)
        assertEquals(17, button.font.size)
        assertTrue(button.font.isBold)
    }

    @Test
    fun `a style that only sets a size keeps the family`() {
        val button = styledButton(ComponentStyle().apply { fontSize = 20 })

        assertEquals(defaultFont.family, button.font.family)
        assertEquals(20, button.font.size)
    }

    @Test
    fun `clearing the style gives the buttons their own font back`() {
        val button = JButton("F5 Copy").apply { font = defaultFont }
        val bar = JPanel().apply { add(button) }
        val factory = FileManagerToolWindowFactory()

        factory.applyCommandBarStyle(bar, ComponentStyle(), ComponentStyle().apply { fontStyle = Font.BOLD })
        factory.applyCommandBarStyle(bar, ComponentStyle(), ComponentStyle())

        assertEquals(defaultFont, button.font)
    }
}
