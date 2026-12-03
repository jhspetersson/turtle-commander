package io.github.jhspetersson.turtlecommander.settings

import org.junit.Assert.*
import org.junit.Test

class ColorRuleManagerTest {

    @Test
    fun `fresh state seeds defaults active when highlighting was on`() {
        val state = TurtleCommanderSettings.State().apply {
            enableFileNameHighlighting = true
        }
        ColorRuleManager.ensureInitialRules(state)
        assertTrue(state.colorRulesInitialized)
        assertEquals(12, state.colorRules.size)
        assertTrue(state.colorRules.all { it.active })
    }

    @Test
    fun `fresh state seeds defaults inactive when highlighting was off`() {
        val state = TurtleCommanderSettings.State().apply {
            enableFileNameHighlighting = false
        }
        ColorRuleManager.ensureInitialRules(state)
        assertTrue(state.colorRulesInitialized)
        assertEquals(12, state.colorRules.size)
        assertTrue(state.colorRules.none { it.active })
    }

    @Test
    fun `seeding is idempotent after first run`() {
        val state = TurtleCommanderSettings.State()
        ColorRuleManager.ensureInitialRules(state)
        val firstRun = state.colorRules.size
        ColorRuleManager.ensureInitialRules(state)
        ColorRuleManager.ensureInitialRules(state)
        assertEquals(firstRun, state.colorRules.size)
    }

    @Test
    fun `seeder does not re-run after user deletes all rules`() {
        val state = TurtleCommanderSettings.State()
        ColorRuleManager.ensureInitialRules(state)
        state.colorRules.clear()
        ColorRuleManager.ensureInitialRules(state)
        assertTrue("seeder must respect colorRulesInitialized flag", state.colorRules.isEmpty())
    }

    @Test
    fun `user modifications survive subsequent ensureInitialRules calls`() {
        val state = TurtleCommanderSettings.State()
        ColorRuleManager.ensureInitialRules(state)
        val gitIdx = state.colorRules.indexOfFirst { it.id == "default:git" }
        state.colorRules[gitIdx].fontColor = "#DEADBE"
        ColorRuleManager.ensureInitialRules(state)
        val gitAfter = state.colorRules.first { it.id == "default:git" }
        assertEquals("#DEADBE", gitAfter.fontColor)
    }

    @Test
    fun `seeded rules cover all built-in project markers`() {
        val state = TurtleCommanderSettings.State()
        ColorRuleManager.ensureInitialRules(state)
        val ids = state.colorRules.map { it.id }.toSet()
        for (expected in listOf(
            "default:idea-project", "default:gradle", "default:maven",
            "default:cargo", "default:npm", "default:python",
            "default:cmake", "default:dotnet", "default:git",
        )) {
            assertTrue("missing default rule: $expected", expected in ids)
        }
    }

    @Test
    fun `seeded rules include symlink defaults`() {
        val state = TurtleCommanderSettings.State()
        ColorRuleManager.ensureInitialRules(state)
        val ids = state.colorRules.map { it.id }.toSet()
        assertTrue("default:symlink-valid" in ids)
        assertTrue("default:symlink-broken" in ids)
    }

    @Test
    fun `seeded rules include the named-pipe default`() {
        val state = TurtleCommanderSettings.State()
        ColorRuleManager.ensureInitialRules(state)
        val ids = state.colorRules.map { it.id }.toSet()
        assertTrue("default:named-pipe" in ids)
    }

    @Test
    fun `getAllRules seeds on first call`() {
        val state = TurtleCommanderSettings.State()
        val all = ColorRuleManager.getAllRules(state)
        assertEquals(12, all.size)
        assertTrue(state.colorRulesInitialized)
    }

    @Test
    fun `resetToDefaults overwrites existing rules and re-adds defaults`() {
        val state = TurtleCommanderSettings.State()
        ColorRuleManager.ensureInitialRules(state)
        state.colorRules.clear()
        state.colorRules.add(SavedColorRule.fromRule(
            ColorRule(id = "custom-1", name = "custom", matchers = listOf(RuleMatcher.Name(PatternKind.GLOB, "*.x")))
        ))
        ColorRuleManager.resetToDefaults(state)
        assertEquals(12, state.colorRules.size)
        assertTrue(state.colorRules.none { it.id == "custom-1" })
    }

    @Test
    fun `getMode defaults to WINNER when string invalid`() {
        val state = TurtleCommanderSettings.State().apply { colorizationMode = "garbage" }
        assertEquals(ColorizationMode.WINNER, ColorRuleManager.getMode(state))
    }

    @Test
    fun `setMode persists as enum name`() {
        val state = TurtleCommanderSettings.State()
        ColorRuleManager.setMode(state, ColorizationMode.LAYERED)
        assertEquals("LAYERED", state.colorizationMode)
        assertEquals(ColorizationMode.LAYERED, ColorRuleManager.getMode(state))
    }
}
