package io.github.jhspetersson.turtlecommander.action

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.components.service
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.wm.ToolWindowManager
import io.github.jhspetersson.turtlecommander.dialog.FileSearchDialog
import io.github.jhspetersson.turtlecommander.service.FileManagerStateService
import io.github.jhspetersson.turtlecommander.ui.*
import io.github.jhspetersson.turtlecommander.ui.getDisplayPath

internal fun findActiveTab(e: AnActionEvent): FileTab? {
    val project = e.project ?: return null
    val toolWindow = ToolWindowManager.getInstance(project).getToolWindow("Turtle Commander") ?: return null
    if (!toolWindow.isVisible) return null
    val stateService = project.service<FileManagerStateService>()
    return stateService.getActiveTab()
}

internal fun isToolWindowActive(e: AnActionEvent): Boolean {
    val project = e.project ?: return false
    val toolWindow = ToolWindowManager.getInstance(project).getToolWindow("Turtle Commander") ?: return false
    // Require the tool window to actually hold focus, not merely be visible. These shortcuts
    // (Ctrl+E, Ctrl+T, Ctrl+S, Alt+←/→, Alt+F1/F2, Ctrl+1..9, TAB, F10) are registered in the
    // global keymap, so gating on visibility alone made them contend with the IDE's own actions
    // (Recent Files, Update Project, editor navigation, bookmarks…) whenever the panel was docked
    // open but the editor had focus.
    return toolWindow.isActive
}

abstract class FileManagerAction : EdtAction() {
    override fun update(e: AnActionEvent) {
        val tab = findActiveTab(e)
        e.presentation.isEnabled = tab != null && tab.hasAnyViewFocus()
    }
}

abstract class WritingFileManagerAction : FileManagerAction() {
    override fun update(e: AnActionEvent) {
        val tab = findActiveTab(e)
        e.presentation.isEnabled = tab != null && tab.hasAnyViewFocus() && tab.currentVfs?.isReadOnly != true
    }
}

class OpenEntryAction : FileManagerAction() {
    override fun actionPerformed(e: AnActionEvent) {
        val tab = findActiveTab(e) ?: return
        tab.openSelectedEntry()
    }
}

class ViewFileAction : FileManagerAction() {
    override fun actionPerformed(e: AnActionEvent) {
        findActiveTab(e)?.viewSelectedFile()
    }
}

class OpenInAppAction : FileManagerAction() {
    override fun actionPerformed(e: AnActionEvent) {
        findActiveTab(e)?.openSelectedInAssociatedApp()
    }
}

class GoUpAction : FileManagerAction() {
    override fun actionPerformed(e: AnActionEvent) {
        val tab = findActiveTab(e) ?: return
        tab.goUp()
    }
}

class BackToRootAction : FileManagerAction() {
    override fun actionPerformed(e: AnActionEvent) {
        findActiveTab(e)?.goToRoot()
    }
}

class RenameAction : FileManagerAction() {
    override fun actionPerformed(e: AnActionEvent) {
        findActiveTab(e)?.startRename()
    }
}

class MultiRenameAction : FileManagerAction() {
    override fun actionPerformed(e: AnActionEvent) {
        findActiveTab(e)?.performMultiRename()
    }
}

class MultiRenameUndoAction : FileManagerAction() {
    override fun update(e: AnActionEvent) {
        super.update(e)
        if (e.presentation.isEnabled) {
            e.presentation.isEnabled = MultiRenameUndo.lastBatch?.isNotEmpty() == true
        }
    }

    override fun actionPerformed(e: AnActionEvent) {
        findActiveTab(e)?.performMultiRenameUndo()
    }
}

class CopyFilesAction : FileManagerAction() {
    override fun actionPerformed(e: AnActionEvent) {
        findActiveTab(e)?.performCopy()
    }
}

class MoveFilesAction : FileManagerAction() {
    override fun actionPerformed(e: AnActionEvent) {
        findActiveTab(e)?.performMove()
    }
}

class CreateDirectoryAction : WritingFileManagerAction() {
    override fun actionPerformed(e: AnActionEvent) {
        findActiveTab(e)?.performCreateDirectory()
    }
}

class CreateFileAction : WritingFileManagerAction() {
    override fun actionPerformed(e: AnActionEvent) {
        findActiveTab(e)?.performCreateFile()
    }
}

class CreateLinkAction : FileManagerAction() {
    override fun actionPerformed(e: AnActionEvent) {
        findActiveTab(e)?.performCreateLink()
    }
}

class DeleteFilesAction : WritingFileManagerAction() {
    override fun actionPerformed(e: AnActionEvent) {
        // Shift+DELETE (and Shift+F8) forces a permanent delete regardless of the
        // "Delete to Recycle Bin" setting. The input event is only present for keyboard/mouse
        // triggers — menu invocations fall back to the configured setting.
        val forcePermanent = e.inputEvent?.isShiftDown == true
        findActiveTab(e)?.performDelete(forcePermanent = forcePermanent)
    }
}

class SwitchPanelAction : EdtAction() {
    override fun update(e: AnActionEvent) {
        e.presentation.isEnabled = isToolWindowActive(e)
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val stateService = project.service<FileManagerStateService>()
        stateService.switchToOtherPanel()
    }
}

class ExecuteCommandAction : EdtAction() {
    override fun update(e: AnActionEvent) {
        e.presentation.isEnabled = isToolWindowActive(e)
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        project.service<FileManagerStateService>().activateCommandInput()
    }
}

class GoToFirstAction : FileManagerAction() {
    override fun actionPerformed(e: AnActionEvent) {
        findActiveTab(e)?.selectFirst()
    }
}

class GoToLastAction : FileManagerAction() {
    override fun actionPerformed(e: AnActionEvent) {
        findActiveTab(e)?.selectLast()
    }
}

class ToggleSelectionAction : FileManagerAction() {
    override fun actionPerformed(e: AnActionEvent) {
        findActiveTab(e)?.toggleSelection()
    }
}

class ToggleSelectionMarkAction : FileManagerAction() {
    override fun actionPerformed(e: AnActionEvent) {
        findActiveTab(e)?.toggleSelectionAndMoveDown()
    }
}

class QuickFilterAction : FileManagerAction() {
    override fun update(e: AnActionEvent) {
        e.presentation.isEnabled = isToolWindowActive(e)
    }

    override fun actionPerformed(e: AnActionEvent) {
        findActiveTab(e)?.showQuickFilter()
    }
}

class ToggleQuickViewAction : EdtAction() {
    override fun update(e: AnActionEvent) {
        val stateService = e.project?.service<FileManagerStateService>()
        e.presentation.isEnabled = isToolWindowActive(e) && stateService?.canToggleQuickView() == true
    }

    override fun actionPerformed(e: AnActionEvent) {
        e.project?.service<FileManagerStateService>()?.toggleQuickView()
    }
}

class SynchronizeDirectoriesAction : FileManagerAction() {
    override fun update(e: AnActionEvent) {
        val tab = findActiveTab(e)
        val twoPanels = e.project?.service<FileManagerStateService>()?.isSinglePanelLayout() == false
        e.presentation.isEnabled = tab != null && tab.hasAnyViewFocus() && twoPanels && tab.getOtherPanelTab() != null
    }

    override fun actionPerformed(e: AnActionEvent) {
        findActiveTab(e)?.performSynchronize()
    }
}

class ShowContextMenuAction : FileManagerAction() {
    override fun actionPerformed(e: AnActionEvent) {
        findActiveTab(e)?.showContextMenu()
    }
}

class SearchFilesAction : FileManagerAction() {
    override fun actionPerformed(e: AnActionEvent) {
        val tab = findActiveTab(e) ?: return
        val project = e.project ?: return
        val dialog = FileSearchDialog(project, tab.currentPath, shownRoot = tab.takeIf { it.isInsideArchive }?.getDisplayPath())
        if (!dialog.showAndGet()) return
        val criteria = dialog.getCriteria()
        val stateService = project.service<FileManagerStateService>()
        (stateService.panelOf(tab) ?: stateService.getActivePanel())?.openSearchTab(criteria)
    }
}

class RefreshAction : FileManagerAction() {
    override fun actionPerformed(e: AnActionEvent) {
        findActiveTab(e)?.refresh()
    }
}

class LeftDriveSelectorAction : EdtAction() {
    override fun update(e: AnActionEvent) {
        e.presentation.isEnabled = isToolWindowActive(e)
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val stateService = project.service<FileManagerStateService>()
        stateService.leftPanel?.showDriveSelector()
    }
}

class RightDriveSelectorAction : EdtAction() {
    override fun update(e: AnActionEvent) {
        e.presentation.isEnabled = isToolWindowActive(e)
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val stateService = project.service<FileManagerStateService>()
        stateService.rightPanel?.showDriveSelector()
    }
}

class NewTabAction : FileManagerAction() {
    override fun update(e: AnActionEvent) {
        e.presentation.isEnabled = isToolWindowActive(e)
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val stateService = project.service<FileManagerStateService>()
        stateService.getActivePanel()?.openNewTab()
    }
}

class ReopenTabAction : FileManagerAction() {
    override fun update(e: AnActionEvent) {
        val project = e.project
        val panel = project?.service<FileManagerStateService>()?.getActivePanel()
        e.presentation.isEnabled = isToolWindowActive(e) && panel?.hasClosedTabs() == true
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val stateService = project.service<FileManagerStateService>()
        stateService.getActivePanel()?.reopenLastClosedTab()
    }
}

class NextTabAction : FileManagerAction() {
    override fun update(e: AnActionEvent) {
        e.presentation.isEnabled = isToolWindowActive(e)
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val stateService = project.service<FileManagerStateService>()
        stateService.getActivePanel()?.selectNextTab()
    }
}

class PreviousTabAction : FileManagerAction() {
    override fun update(e: AnActionEvent) {
        e.presentation.isEnabled = isToolWindowActive(e)
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val stateService = project.service<FileManagerStateService>()
        stateService.getActivePanel()?.selectPreviousTab()
    }
}

class QuickAccessFavoriteAction : EdtAction() {
    override fun update(e: AnActionEvent) {
        e.presentation.isEnabled = isToolWindowActive(e)
        val slot = extractSlot(e) ?: return
        val project = e.project ?: return
        val stateService = project.service<FileManagerStateService>()
        val favorites = stateService.getFavorites()
        val path = favorites.getOrNull(slot - 1)
        e.presentation.text = if (path != null) {
            "Go to ${favoriteDisplayName(path)}"
        } else {
            "Favorite $slot (not set)"
        }
        e.presentation.isEnabled = e.presentation.isEnabled && path != null
    }

    override fun actionPerformed(e: AnActionEvent) {
        val slot = extractSlot(e) ?: return
        val project = e.project ?: return
        val stateService = project.service<FileManagerStateService>()
        val path = stateService.getFavorites().getOrNull(slot - 1) ?: return
        val target = favoritePathOrNull(path) ?: return
        val panel = stateService.getActivePanel() ?: return
        panel.openDirectoryInNewTab(target)
    }

    private fun extractSlot(e: AnActionEvent): Int? {
        return e.actionManager.getId(this)?.substringAfterLast('.')?.toIntOrNull()
    }
}

class QuitAction : EdtAction() {
    override fun update(e: AnActionEvent) {
        e.presentation.isEnabled = isToolWindowActive(e)
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val toolWindow = ToolWindowManager.getInstance(project).getToolWindow("Turtle Commander") ?: return
        toolWindow.hide()
    }
}

class OpenInTurtleCommanderAction : AnAction(), DumbAware {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabledAndVisible = openTarget(e) != null
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val target = openTarget(e) ?: return

        val toolWindow = ToolWindowManager.getInstance(project).getToolWindow("Turtle Commander") ?: return
        toolWindow.activate {
            val stateService = project.service<FileManagerStateService>()
            val panel = stateService.getActivePanel() ?: return@activate
            when (target) {
                is OpenTarget.Local -> if (target.isDirectory) {
                    panel.openDirectoryInNewTab(target.path)
                } else {
                    val dir = target.path.parent ?: return@activate
                    panel.openDirectoryInNewTab(dir, target.path.fileName.toString())
                }
                is OpenTarget.ArchiveEntry ->
                    panel.openArchiveEntryInNewTab(target.archivePath, target.entryPath, target.isDirectory)
            }
        }
    }

    private fun openTarget(e: AnActionEvent): OpenTarget? =
        e.getData(CommonDataKeys.VIRTUAL_FILE)?.let { OpenTarget.of(it) }
            ?: e.getData(CommonDataKeys.VIRTUAL_FILE_ARRAY)?.firstOrNull()?.let { OpenTarget.of(it) }
            ?: OpenTargetResolver.EP.extensionList.firstNotNullOfOrNull { it.resolve(e) }
}
