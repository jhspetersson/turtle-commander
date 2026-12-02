package io.github.jhspetersson.turtlecommander.integration

import com.intellij.openapi.components.service
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import io.github.jhspetersson.turtlecommander.model.FileEntry
import io.github.jhspetersson.turtlecommander.service.ColorizationService
import io.github.jhspetersson.turtlecommander.service.FileManagerStateService
import io.github.jhspetersson.turtlecommander.settings.ColorRule
import io.github.jhspetersson.turtlecommander.settings.ColorizationMode
import io.github.jhspetersson.turtlecommander.settings.PatternKind
import io.github.jhspetersson.turtlecommander.settings.RuleMatcher
import io.github.jhspetersson.turtlecommander.settings.RuleStyle
import io.github.jhspetersson.turtlecommander.settings.TurtleCommanderSettings
import io.github.jhspetersson.turtlecommander.ui.FileManagerPanel
import io.github.jhspetersson.turtlecommander.ui.FileTab
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger

class ColorRuleRefreshIntegrationTest : BasePlatformTestCase() {

    private lateinit var tempDir: Path
    private lateinit var tab: FileTab
    private val parentDisposable = Disposer.newDisposable("turtle-test-color-rule-refresh")

    override fun setUp() {
        super.setUp()
        TurtleCommanderSettings.getInstance().state.defaultViewMode = "TABLE"
        tempDir = Files.createTempDirectory("turtle-test-color-rule-refresh-")
        Files.createDirectories(tempDir.resolve("repo/.git"))
        val panel = FileManagerPanel(project = project, initialPath = tempDir, otherPanelPathProvider = { tempDir })
        panel.parentDisposable = parentDisposable
        panel.restoreState(FileManagerStateService.PanelState(), project.service())
        tab = panel.getActiveTab()!!
        waitFor("listing") { tableNames().contains("repo") }
    }

    override fun tearDown() {
        try {
            Disposer.dispose(parentDisposable)
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            tempDir.toFile().deleteRecursively()
        } finally {
            super.tearDown()
        }
    }

    private fun waitFor(description: String, condition: () -> Boolean) {
        repeat(100) {
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            if (condition()) return
            Thread.sleep(100)
        }
        fail("Timed out waiting for $description")
    }

    private fun tableNames(): List<String> =
        (0 until tab.tableModel.rowCount).mapNotNull { tab.tableModel.getEntryAt(it)?.name }

    fun testRefreshDropsTheRememberedFolderContents() {
        val resolver = ColorizationService.getInstance().resolver
        val originalReader = resolver.readChildNames
        val reads = AtomicInteger()
        val repo = tempDir.resolve("repo")
        resolver.readChildNames = { path ->
            if (path == repo) reads.incrementAndGet()
            originalReader(path)
        }
        try {
            val rule = ColorRule(
                id = "git",
                name = "git",
                priority = 10,
                matchers = listOf(RuleMatcher.Contains(PatternKind.EXACT, ".git")),
                style = RuleStyle(fontColor = "#AAA"),
            )
            val entry = FileEntry(name = "repo", path = repo, isDirectory = true, size = 0, lastModified = null, permissions = "")
            resolver.clearCache()
            resolver.resolve(entry, listOf(rule), ColorizationMode.WINNER, enabled = true)
            waitFor("folder contents remembered") { resolver.isCached(repo) }
            val readsBefore = reads.get()
            val generation = tab.navigationGeneration.get()

            tab.refresh()
            waitFor("relist") { tab.navigationGeneration.get() > generation }
            resolver.resolve(entry, listOf(rule), ColorizationMode.WINNER, enabled = true)

            waitFor("folder contents read again") { reads.get() > readsBefore }
        } finally {
            resolver.readChildNames = originalReader
            resolver.clearCache()
        }
    }
}
