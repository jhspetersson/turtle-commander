package io.github.jhspetersson.turtlecommander.action

import com.intellij.ide.actions.RevealFileAction
import com.intellij.openapi.actionSystem.ActionPlaces
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.components.service
import io.github.jhspetersson.turtlecommander.dialog.FileSearchDialog
import io.github.jhspetersson.turtlecommander.service.FileManagerStateService
import io.github.jhspetersson.turtlecommander.ui.FileManagerPanel
import io.github.jhspetersson.turtlecommander.ui.openDirectoryInSystemExplorer
import io.github.jhspetersson.turtlecommander.ui.getDisplayPath

object TabContextMenuState {
    var clickedTabIndex: Int = -1
    var clickedPanel: FileManagerPanel? = null

    /** Release the panel reference once the tab context menu closes (see the popup listener). */
    fun clear() {
        clickedTabIndex = -1
        clickedPanel = null
    }
}

abstract class TabContextAction : EdtAction() {
    override fun update(e: AnActionEvent) {
        val (panel, _) = resolveTabContext(e)
        e.presentation.isEnabled = panel != null
    }

    protected fun resolveTabContext(e: AnActionEvent): Pair<FileManagerPanel?, Int> {
        // Trust the clicked-tab state only when actually invoked from the tab context menu.
        if (e.place == ActionPlaces.POPUP) {
            val contextPanel = TabContextMenuState.clickedPanel
            if (contextPanel != null && TabContextMenuState.clickedTabIndex >= 0) {
                return contextPanel to TabContextMenuState.clickedTabIndex
            }
        }
        // Keyboard shortcut (e.g. Ctrl+W) or Find Action: the cached state is stale and could
        // target a tab in the wrong panel — or even a different project. Only act when the tool
        // window has focus, and operate on its active tab.
        if (!isToolWindowActive(e)) return null to -1
        val project = e.project ?: return null to -1
        val panel = project.service<FileManagerStateService>().getActivePanel() ?: return null to -1
        val index = panel.getActiveTabIndex()
        return if (index >= 0) panel to index else null to -1
    }
}

class CloseTabAction : TabContextAction() {
    override fun update(e: AnActionEvent) {
        val (panel, _) = resolveTabContext(e)
        e.presentation.isEnabled = panel != null && panel.getRealTabCount() > 1
    }

    override fun actionPerformed(e: AnActionEvent) {
        val (panel, tabIndex) = resolveTabContext(e)
        panel?.closeTab(tabIndex)
    }
}

class CloseOtherTabsAction : TabContextAction() {
    override fun update(e: AnActionEvent) {
        val (panel, _) = resolveTabContext(e)
        e.presentation.isEnabled = panel != null && panel.getRealTabCount() > 1
    }

    override fun actionPerformed(e: AnActionEvent) {
        val (panel, tabIndex) = resolveTabContext(e)
        panel?.closeOtherTabs(tabIndex)
    }
}

class CloseAllTabsAction : TabContextAction() {
    override fun update(e: AnActionEvent) {
        val (panel, _) = resolveTabContext(e)
        e.presentation.isEnabled = panel != null && panel.getRealTabCount() > 1
    }

    override fun actionPerformed(e: AnActionEvent) {
        val (panel, _) = resolveTabContext(e)
        panel?.closeAllTabs()
    }
}

class CloseDuplicateTabsAction : TabContextAction() {
    override fun update(e: AnActionEvent) {
        val (panel, tabIndex) = resolveTabContext(e)
        e.presentation.isEnabled = panel != null && tabIndex >= 0 && panel.hasDuplicateTabs(tabIndex)
    }

    override fun actionPerformed(e: AnActionEvent) {
        val (panel, tabIndex) = resolveTabContext(e)
        panel?.closeDuplicateTabs(tabIndex)
    }
}

class DuplicateTabAction : TabContextAction() {
    override fun update(e: AnActionEvent) {
        val (panel, tabIndex) = resolveTabContext(e)
        val tab = panel?.getTabAt(tabIndex)
        e.presentation.isEnabled = tab != null
    }

    override fun actionPerformed(e: AnActionEvent) {
        val (panel, tabIndex) = resolveTabContext(e)
        panel?.duplicateTab(tabIndex)
    }
}

class CloseTabsToTheLeftAction : TabContextAction() {
    override fun update(e: AnActionEvent) {
        val (panel, tabIndex) = resolveTabContext(e)
        e.presentation.isEnabled = panel != null && tabIndex > 0
    }

    override fun actionPerformed(e: AnActionEvent) {
        val (panel, tabIndex) = resolveTabContext(e)
        panel?.closeTabsToTheLeft(tabIndex)
    }
}

class CloseTabsToTheRightAction : TabContextAction() {
    override fun update(e: AnActionEvent) {
        val (panel, tabIndex) = resolveTabContext(e)
        e.presentation.isEnabled = panel != null && tabIndex < panel.getRealTabCount() - 1
    }

    override fun actionPerformed(e: AnActionEvent) {
        val (panel, tabIndex) = resolveTabContext(e)
        panel?.closeTabsToTheRight(tabIndex)
    }
}

class TabSearchInDirectoryAction : TabContextAction() {
    override fun update(e: AnActionEvent) {
        val (panel, tabIndex) = resolveTabContext(e)
        val tab = panel?.getTabAt(tabIndex)
        e.presentation.isEnabledAndVisible = tab != null && tab.currentVfs == null
    }

    override fun actionPerformed(e: AnActionEvent) {
        val (panel, tabIndex) = resolveTabContext(e)
        val tab = panel?.getTabAt(tabIndex) ?: return
        val project = e.project ?: return
        val dialog = FileSearchDialog(project, tab.currentPath, shownRoot = tab.takeIf { it.isInsideArchive }?.getDisplayPath())
        if (!dialog.showAndGet()) return
        val criteria = dialog.getCriteria()
        panel.openSearchTab(criteria)
    }
}

class TabOpenInExplorerAction : TabContextAction() {
    override fun update(e: AnActionEvent) {
        val (panel, tabIndex) = resolveTabContext(e)
        val tab = panel?.getTabAt(tabIndex)
        e.presentation.isEnabledAndVisible = tab != null && tab.currentVfs == null
        e.presentation.text = RevealFileAction.getActionName()
    }

    override fun actionPerformed(e: AnActionEvent) {
        val (panel, tabIndex) = resolveTabContext(e)
        val tab = panel?.getTabAt(tabIndex) ?: return
        openDirectoryInSystemExplorer(tab.currentPath)
    }
}

class TabRefreshAction : TabContextAction() {
    override fun update(e: AnActionEvent) {
        val (panel, tabIndex) = resolveTabContext(e)
        val tab = panel?.getTabAt(tabIndex)
        e.presentation.isEnabledAndVisible = tab != null
    }

    override fun actionPerformed(e: AnActionEvent) {
        val (panel, tabIndex) = resolveTabContext(e)
        val tab = panel?.getTabAt(tabIndex) ?: return
        tab.refresh()
    }
}

class TabAddToFavoritesAction : TabContextAction() {
    override fun update(e: AnActionEvent) {
        val (panel, tabIndex) = resolveTabContext(e)
        val tab = panel?.getTabAt(tabIndex)
        e.presentation.isEnabledAndVisible = tab != null && tab.currentVfs == null
    }

    override fun actionPerformed(e: AnActionEvent) {
        val (panel, tabIndex) = resolveTabContext(e)
        val tab = panel?.getTabAt(tabIndex) ?: return
        val project = e.project ?: return
        val stateService = project.service<FileManagerStateService>()
        stateService.addFavorite(tab.currentPath.toString())
    }
}
