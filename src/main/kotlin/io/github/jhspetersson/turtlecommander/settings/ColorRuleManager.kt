package io.github.jhspetersson.turtlecommander.settings

/**
 * CRUD + seeding for the user's color-rule list, mirroring [ThemeManager].
 *
 * On first use, the manager seeds the built-in rules. If the
 * [TurtleCommanderSettings.State.enableFileNameHighlighting] master switch was
 * off at seed time, every seeded rule is written with `active=false` — the
 * user can enable individual rules later without re-typing them.
 *
 * After seeding [TurtleCommanderSettings.State.colorRulesInitialized] flips to
 * true and the seeder becomes a no-op even if the user deleted every rule.
 */
object ColorRuleManager {

    fun ensureInitialRules(state: TurtleCommanderSettings.State) {
        val defaultsActive = state.enableFileNameHighlighting
        if (!state.colorRulesInitialized) {
            for (rule in ColorRuleDefaults.builtinRules()) {
                state.colorRules.add(SavedColorRule.fromRule(rule.copy(active = defaultsActive)))
            }
            state.colorRulesInitialized = true
        }
    }

    fun getAllRules(state: TurtleCommanderSettings.State): List<ColorRule> {
        ensureInitialRules(state)
        return state.colorRules.map { it.toRule() }
    }

    /** Ordered for evaluation: highest priority first, tie-breaker by name. */
    fun getActiveRulesForEvaluation(state: TurtleCommanderSettings.State): List<ColorRule> =
        getAllRules(state).filter { it.active }

    /** Overwrite the ruleset with a fresh copy of the built-in defaults. */
    fun resetToDefaults(state: TurtleCommanderSettings.State) {
        state.colorRules.clear()
        for (rule in ColorRuleDefaults.builtinRules()) {
            state.colorRules.add(SavedColorRule.fromRule(rule))
        }
        state.colorRulesInitialized = true
    }

    fun getMode(state: TurtleCommanderSettings.State): ColorizationMode =
        runCatching { ColorizationMode.valueOf(state.colorizationMode) }.getOrDefault(ColorizationMode.WINNER)

    fun setMode(state: TurtleCommanderSettings.State, mode: ColorizationMode) {
        state.colorizationMode = mode.name
    }
}
