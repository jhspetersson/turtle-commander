package io.github.jhspetersson.turtlecommander.settings

import com.intellij.testFramework.fixtures.BasePlatformTestCase

class ThemeSaveConfigurableTest : BasePlatformTestCase() {

    private lateinit var configurable: TurtleCommanderConfigurable
    private var savedThemeName = ""

    override fun setUp() {
        super.setUp()
        val settings = TurtleCommanderSettings.getInstance().state
        savedThemeName = settings.themeName
        settings.themeName = ""
        configurable = TurtleCommanderConfigurable(project)
        configurable.createComponent()
        configurable.reset()
        ThemeManager.saveTheme(draft(), Theme("Kept", panelStyle = ThemeStyle(fontColor = "#112233")))
        configurable.rebuildThemeCombo()
    }

    override fun tearDown() {
        try {
            configurable.disposeUIResources()
            TurtleCommanderSettings.getInstance().state.themeName = savedThemeName
        } finally {
            super.tearDown()
        }
    }

    private fun draft() = configurable.themeDraft!!.state

    private fun keptColor(): String =
        ThemeManager.getAllThemes(draft()).first { it.name == "Kept" }.panelStyle.fontColor

    fun testSavingUnderAnExistingNameAsksAndKeepsTheThemeWhenDeclined() {
        val asked = mutableListOf<String>()

        val saved = configurable.saveThemeAs("Kept") { asked.add(it); false }

        assertFalse(saved)
        assertEquals(listOf("Kept"), asked)
        assertEquals("#112233", keptColor())
    }

    fun testSavingUnderAnExistingNameReplacesTheThemeWhenConfirmed() {
        val saved = configurable.saveThemeAs("Kept") { true }

        assertTrue(saved)
        assertFalse("#112233" == keptColor())
        assertEquals("Kept", (configurable.themeCombo!!.selectedItem as Theme).name)
    }

    fun testSavingUnderANewNameDoesNotAsk() {
        val asked = mutableListOf<String>()

        val saved = configurable.saveThemeAs("Brand New") { asked.add(it); true }

        assertTrue(saved)
        assertEquals(emptyList<String>(), asked)
        assertTrue(ThemeManager.getAllThemes(draft()).any { it.name == "Brand New" })
    }
}
