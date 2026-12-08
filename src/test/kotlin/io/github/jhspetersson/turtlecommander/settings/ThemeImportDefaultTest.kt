package io.github.jhspetersson.turtlecommander.settings

import org.junit.Assert.assertEquals
import org.junit.Test

class ThemeImportDefaultTest {

    @Test
    fun `importing a theme named Default with overwrite keeps the built-in one`() {
        val state = TurtleCommanderSettings.State()
        ThemeManager.ensureInitialThemes(state)
        val imported = Theme(name = Theme.DEFAULT.name, panelStyle = ThemeStyle(fontSize = 33))

        val (result, name) = ThemeManager.importThemeToState(state, imported, overwrite = true)

        assertEquals(ThemeManager.ImportResult.Renamed, result)
        assertEquals("Default (2)", name)
        assertEquals(0, state.themes.first { it.name == Theme.DEFAULT.name }.toTheme().panelStyle.fontSize)
        assertEquals(33, state.themes.first { it.name == "Default (2)" }.toTheme().panelStyle.fontSize)
    }

    @Test
    fun `another theme is still overwritten when asked`() {
        val state = TurtleCommanderSettings.State()
        ThemeManager.ensureInitialThemes(state)
        val other = Theme.INITIAL_THEMES.first { it.name != Theme.DEFAULT.name }.name

        val (result, _) = ThemeManager.importThemeToState(state, Theme(name = other, panelStyle = ThemeStyle(fontSize = 33)), overwrite = true)

        assertEquals(ThemeManager.ImportResult.Replaced, result)
        assertEquals(33, state.themes.first { it.name == other }.toTheme().panelStyle.fontSize)
    }
}
