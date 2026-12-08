package io.github.jhspetersson.turtlecommander.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.actionSystem.ActionPlaces
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.util.ui.JBUI
import io.github.jhspetersson.turtlecommander.action.TabContextMenuState
import io.github.jhspetersson.turtlecommander.dialog.FileSearchCriteria
import io.github.jhspetersson.turtlecommander.model.FileEntry
import io.github.jhspetersson.turtlecommander.service.FavoritesChangeListener
import io.github.jhspetersson.turtlecommander.service.FileManagerStateService
import io.github.jhspetersson.turtlecommander.service.FileOperationService
import io.github.jhspetersson.turtlecommander.settings.TurtleCommanderSettings
import io.github.jhspetersson.turtlecommander.vfs.resolveEntryPath
import java.awt.*
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.event.MouseMotionAdapter
import java.nio.file.Path
import javax.swing.*

class FileManagerPanel(
    private val project: Project,
    private val initialPath: Path,
    private val otherPanelPathProvider: () -> Path?,
) : JPanel(BorderLayout()) {

    private val tabbedPane = ReservedTabAreaTabbedPane()
    private val defaultTabFont: Font = tabbedPane.font
    private val defaultTabBg = UIManager.getColor("TabbedPane.background")
    private val addTabPlaceholder = JPanel()
    var otherPanel: FileManagerPanel? = null
    private var stateService: FileManagerStateService? = null

    /**
     * Parent for the Disposer registrations of every tab this panel creates (the factory
     * passes the tool window's disposable). Without it, tabs are only disposed when the
     * user closes them — a tab left inside an archive at project close would keep its
     * ZipFileSystem handles open and leak its extraction temp directory.
     */
    var parentDisposable: Disposable? = null

    private val tableViewButton = ViewModeButton(AllIcons.Actions.PreviewDetails, "Table view", true)
    private val listViewButton = ViewModeButton(AllIcons.Actions.ListFiles, "List view", false)
    private val thumbnailViewButton = ViewModeButton(AllIcons.Actions.PreviewDetailsVertically, "Thumbnail view", false)
    private val treeViewButton = ViewModeButton(AllIcons.Actions.ShowAsTree, "Tree view", false)
    private val nestedFilesButton = ViewModeButton(AllIcons.ObjectBrowser.FlattenModules, "Show all nested files", false)
    private var viewTogglePanel: JPanel

    private var dragSourceIndex = -1
    private var dropTargetIndex = -1
    private var dragActive = false
    private var dragStartPoint: Point? = null

    private data class ClosedTabEntry(val state: FileManagerStateService.TabState, val index: Int)
    private val closedTabs: ArrayDeque<ClosedTabEntry> = ArrayDeque()
    private val closedTabsLimit = 32
    private val directoryChangeListeners = mutableListOf<() -> Unit>()
    private val cards = CardLayout()
    private val cardHost = JPanel(cards)
    private var quickViewWatcher: (() -> Unit)? = null

    internal var quickView: QuickViewPanel? = null
        private set

    val isQuickViewShown: Boolean get() = quickView != null

    init {
        appendPlusTab()

        tabbedPane.addChangeListener {
            val plusIndex = tabbedPane.indexOfComponent(addTabPlaceholder)
            if (tabbedPane.selectedIndex == plusIndex && plusIndex > 0) {
                tabbedPane.selectedIndex = plusIndex - 1
            }
            syncViewToggle()
            getActiveTab()?.revalidateIfStale()
            fireDirectoryChanged()
            quickViewWatcher?.invoke()
        }

        tabbedPane.addMouseListener(object : MouseAdapter() {
            override fun mousePressed(e: MouseEvent) {
                handlePopup(e)
                if (SwingUtilities.isMiddleMouseButton(e)) {
                    val tabIndex = getTabIndexAt(e.point)
                    val plusIndex = tabbedPane.indexOfComponent(addTabPlaceholder)
                    if (tabIndex >= 0 && tabIndex != plusIndex) {
                        closeTab(tabIndex)
                    }
                    return
                }
                if (!e.isPopupTrigger && SwingUtilities.isLeftMouseButton(e)) {
                    val tabIndex = getTabIndexAt(e.point)
                    val plusIndex = tabbedPane.indexOfComponent(addTabPlaceholder)
                    if (tabIndex == plusIndex && plusIndex >= 0) {
                        openNewTab()
                        return
                    }
                    val realTabCount = if (plusIndex >= 0) tabbedPane.tabCount - 1 else tabbedPane.tabCount
                    if (tabIndex >= 0 && realTabCount > 1) {
                        dragSourceIndex = tabIndex
                        dragStartPoint = e.point
                    }
                }
            }

            override fun mouseReleased(e: MouseEvent) {
                handlePopup(e)
                if (dragActive && dragSourceIndex >= 0) {
                    performDrop(e)
                }
                dragSourceIndex = -1
                dropTargetIndex = -1
                dragActive = false
                dragStartPoint = null
                tabbedPane.repaint()
            }

            private fun handlePopup(e: MouseEvent) {
                if (!e.isPopupTrigger) return
                val tabIndex = getTabIndexAt(e.point)
                val plusIndex = tabbedPane.indexOfComponent(addTabPlaceholder)
                if (tabIndex < 0 || tabIndex == plusIndex) return

                TabContextMenuState.clickedTabIndex = tabIndex
                TabContextMenuState.clickedPanel = this@FileManagerPanel

                val am = ActionManager.getInstance()
                val group = am.getAction("TurtleCommander.TabContextMenu") as? DefaultActionGroup ?: return
                val popupMenu = am.createActionPopupMenu(ActionPlaces.POPUP, group)
                popupMenu.component.clearStateOnClose { TabContextMenuState.clear() }
                popupMenu.component.show(tabbedPane, e.x, e.y)
            }
        })

        tabbedPane.addMouseMotionListener(object : MouseMotionAdapter() {
            override fun mouseDragged(e: MouseEvent) {
                if (dragSourceIndex < 0) return
                val start = dragStartPoint ?: return
                if (!dragActive && start.distance(e.point) < 5) return
                dragActive = true
                tabbedPane.cursor = Cursor.getPredefinedCursor(Cursor.MOVE_CURSOR)

                // Check if dragging over the other panel
                val screenPoint = e.locationOnScreen
                val other = otherPanel
                if (other != null && other.tabbedPane.isShowing) {
                    val otherLocation = other.tabbedPane.locationOnScreen
                    val otherBounds = Rectangle(otherLocation.x, otherLocation.y,
                        other.tabbedPane.width, other.tabbedPane.height)
                    if (otherBounds.contains(screenPoint)) {
                        // Over other panel — update its drop indicator
                        val localPoint = Point(screenPoint.x - otherLocation.x, screenPoint.y - otherLocation.y)
                        other.updateDropIndicator(localPoint)
                        dropTargetIndex = -1
                        tabbedPane.repaint()
                        return
                    } else {
                        other.clearDropIndicator()
                    }
                }

                // Over this panel
                val plusIndex = tabbedPane.indexOfComponent(addTabPlaceholder)
                val tabIndex = getTabIndexAt(e.point)
                dropTargetIndex = when {
                    tabIndex >= 0 && tabIndex != plusIndex && tabIndex != dragSourceIndex -> tabIndex
                    // Allow dropping on or past the "+" tab → insert before "+"
                    tabIndex == plusIndex || (tabIndex < 0 && e.point.x > 0) -> {
                        if (dragSourceIndex != plusIndex - 1) plusIndex else -1
                    }
                    else -> -1
                }
                tabbedPane.repaint()
            }
        })

        viewTogglePanel = JPanel(FlowLayout(FlowLayout.RIGHT, 0, 0)).apply {
            isOpaque = false
            border = JBUI.Borders.empty(8, 0, 0, 8)
            val group = ButtonGroup()
            group.add(tableViewButton)
            group.add(listViewButton)
            group.add(thumbnailViewButton)
            group.add(treeViewButton)
            add(tableViewButton)
            add(listViewButton)
            add(thumbnailViewButton)
            add(treeViewButton)

            add(Box.createHorizontalStrut(12))
            add(nestedFilesButton)
        }
        tabbedPane.tabAreaRightReserve = { viewTogglePanel.preferredSize.width }

        nestedFilesButton.addActionListener {
            getActiveTab()?.setShowAllNestedFiles(nestedFilesButton.isSelected)
        }
        tableViewButton.addActionListener {
            getActiveTab()?.setViewMode(ViewMode.TABLE)
        }
        listViewButton.addActionListener {
            getActiveTab()?.setViewMode(ViewMode.LIST)
        }
        thumbnailViewButton.addActionListener {
            getActiveTab()?.setViewMode(ViewMode.THUMBNAIL)
        }
        treeViewButton.addActionListener {
            getActiveTab()?.setViewMode(ViewMode.TREE)
        }

        val tabbedPaneWrapper = DraggableTabbedPaneWrapper(tabbedPane, this)
        val layeredWrapper = JPanel().apply {
            isOpaque = false
            layout = OverlayLayout(this)

            val topRight = JPanel(BorderLayout()).apply {
                isOpaque = false
                add(viewTogglePanel, BorderLayout.EAST)
            }
            val toggleOverlay = JPanel(BorderLayout()).apply {
                isOpaque = false
                add(topRight, BorderLayout.NORTH)
            }
            toggleOverlay.alignmentX = 0.5f
            toggleOverlay.alignmentY = 0.5f
            tabbedPaneWrapper.alignmentX = 0.5f
            tabbedPaneWrapper.alignmentY = 0.5f
            add(toggleOverlay)
            add(tabbedPaneWrapper)
        }

        cardHost.add(layeredWrapper, CARD_TABS)
        add(cardHost, BorderLayout.CENTER)

        applyTabbedPaneStyle()
    }

    private fun applyTabbedPaneStyle() {
        val settings = TurtleCommanderSettings.getInstance()
        val tabStyle = settings.state.styles.tabStyle
        val tabFont = settings.getTabFont(defaultTabFont)
        if (tabFont != null) tabbedPane.font = tabFont
        val tabBg = tabStyle.parsedBackgroundColor()
        if (tabBg != null) tabbedPane.background = tabBg
    }

    private fun updateDropIndicator(localPoint: Point) {
        val plusIndex = tabbedPane.indexOfComponent(addTabPlaceholder)
        val tabIndex = getTabIndexAt(localPoint)
        dropTargetIndex = if (tabIndex >= 0 && tabIndex != plusIndex) tabIndex else plusIndex
        tabbedPane.repaint()
    }

    private fun clearDropIndicator() {
        if (dropTargetIndex >= 0) {
            dropTargetIndex = -1
            tabbedPane.repaint()
        }
    }

    private fun performDrop(e: MouseEvent) {
        tabbedPane.cursor = Cursor.getDefaultCursor()

        val screenPoint = e.locationOnScreen
        val other = otherPanel
        if (other != null && other.tabbedPane.isShowing) {
            val otherLocation = other.tabbedPane.locationOnScreen
            val otherBounds = Rectangle(otherLocation.x, otherLocation.y,
                other.tabbedPane.width, other.tabbedPane.height)
            if (otherBounds.contains(screenPoint)) {
                // Drop on other panel — move tab there
                val targetIdx = other.dropTargetIndex
                other.clearDropIndicator()
                moveTabToOtherPanel(dragSourceIndex, other, targetIdx)
                return
            }
        }

        // Drop within same panel — reorder
        if (dropTargetIndex >= 0 && dropTargetIndex != dragSourceIndex) {
            reorderTab(dragSourceIndex, dropTargetIndex)
        }
    }

    internal fun reorderTab(fromIndex: Int, toIndex: Int) {
        val component = tabbedPane.getComponentAt(fromIndex)
        val title = tabbedPane.getTitleAt(fromIndex)
        val tabComponent = tabbedPane.getTabComponentAt(fromIndex)

        // Save border — JBTabbedPane.insertTab calls UIUtil.addInsets which accumulates
        val savedBorder = (component as? JComponent)?.border

        tabbedPane.removeTabAt(fromIndex)
        val adjustedTo = if (fromIndex < toIndex) toIndex - 1 else toIndex
        tabbedPane.insertTab(title, null, component, null, adjustedTo)

        // Restore border to prevent inset accumulation
        (component as? JComponent)?.border = savedBorder

        tabbedPane.setTabComponentAt(adjustedTo, tabComponent)
        tabbedPane.selectedIndex = adjustedTo
    }

    internal fun moveTabToOtherPanel(sourceIndex: Int, target: FileManagerPanel, targetIndex: Int) {
        val fileTab = tabbedPane.getComponentAt(sourceIndex) as? FileTab ?: return
        val realTabCount = tabbedPane.tabCount - 1

        // Remove from source (but keep at least one tab)
        if (realTabCount > 1) {
            tabbedPane.removeTabAt(sourceIndex)
        } else {
            return
        }

        // Add to target panel
        val plusIndex = target.tabbedPane.indexOfComponent(target.addTabPlaceholder)
        val insertAt = if (targetIndex in 0 until plusIndex) targetIndex else plusIndex
        val title = fileTab.tabTitle()

        // Save border — JBTabbedPane.insertTab calls UIUtil.addInsets which accumulates
        val savedBorder = fileTab.border

        target.tabbedPane.insertTab(title, null, fileTab, null, insertAt)

        // Restore border to prevent inset accumulation
        fileTab.border = savedBorder

        target.tabbedPane.setTabComponentAt(insertAt, target.createTabHeader(title, fileTab))
        fileTab.onSelectionShown = { tab -> target.selectionShown(tab) }
        target.tabbedPane.selectedIndex = insertAt

        // Update the tab's callbacks to point to the new panel context
        fileTab.updatePanelCallbacks(
            otherPanelPathProvider = { target.otherPanel?.getActiveTab()?.realFilesystemPath },
            onDirectoryChanged = { tab -> target.directoryChanged(tab) },
            onRefreshOtherPanel = { target.otherPanel?.refreshActiveTab(requestFocus = false) },
            otherPanelTabProvider = { target.otherPanel?.getActiveTab() },
        )
    }

    fun getDropIndicatorRect(): Rectangle? {
        if (dropTargetIndex < 0) return null
        val bounds = tabbedPane.getBoundsAt(dropTargetIndex) ?: return null
        return Rectangle(bounds.x, bounds.y, 2, bounds.height)
    }

    fun restoreState(panelState: FileManagerStateService.PanelState, stateService: FileManagerStateService) {
        this.stateService = stateService
        parentDisposable?.let { disposable ->
            project.messageBus.connect(disposable).subscribe(
                FileManagerStateService.FAVORITES_TOPIC,
                object : FavoritesChangeListener {
                    override fun favoritesChanged() = refreshTabIcons()
                },
            )
        }
        // Only parse-check the saved paths here — this runs on the EDT during tool-window
        // creation, and stat'ing each path (the historical existence filter) can block for
        // seconds on a stale network share. A tab whose directory no longer exists is
        // handled by its initial navigateTo, which falls back to the nearest existing
        // ancestor on an IO thread.
        val validTabs = panelState.tabs.mapNotNull { tabState ->
            val path = try { Path.of(tabState.path) } catch (_: Exception) { null }
            path?.let { tabState to it }
        }
        if (validTabs.isEmpty()) {
            addNewTab(initialPath)
        } else {
            for ((tabState, path) in validTabs) {
                addNewTab(path, tabState = tabState)
            }
            val idx = panelState.selectedTabIndex.coerceIn(0, (tabbedPane.tabCount - 2).coerceAtLeast(0))
            tabbedPane.selectedIndex = idx
        }
        syncViewToggle()
    }

    fun saveState(): FileManagerStateService.PanelState {
        val state = FileManagerStateService.PanelState()
        val plusIndex = tabbedPane.indexOfComponent(addTabPlaceholder)
        for (i in 0 until tabbedPane.tabCount) {
            if (i == plusIndex) continue
            val tab = tabbedPane.getComponentAt(i) as? FileTab ?: continue
            state.tabs.add(tab.saveTabState())
        }
        // Map tabbedPane.selectedIndex to position within saved FileTab-only list
        val selected = tabbedPane.selectedIndex
        var fileTabIdx = -1
        var fileTabCount = 0
        for (i in 0 until tabbedPane.tabCount) {
            if (i == plusIndex) continue
            if (tabbedPane.getComponentAt(i) is FileTab) {
                if (i == selected) fileTabIdx = fileTabCount
                fileTabCount++
            }
        }
        state.selectedTabIndex = if (fileTabIdx >= 0) fileTabIdx else (state.tabs.size - 1).coerceAtLeast(0)
        return state
    }

    fun openNewTab() {
        val currentTab = getActiveTab()
        if (currentTab != null && openInsideArchiveInNewTab(currentTab, currentTab.currentPath, null)) return
        addNewTab(currentTab?.currentPath ?: initialPath)
        focusActiveTab()
    }

    fun openDirectoryInNewTab(path: Path, selectName: String? = null) {
        val owner = archiveTabOwning(path)
        if (owner != null && openInsideArchiveInNewTab(owner, path, selectName)) return
        addNewTab(path, selectName)
        focusActiveTab()
    }

    private fun archiveTabOwning(path: Path): FileTab? {
        val panels = (listOfNotNull(stateService?.leftPanel, stateService?.rightPanel) + this).distinct()
        return panels.flatMap { it.tabs() }.firstOrNull { tab -> tab.vfsStack.any { it.vfs.owns(path) } }
    }

    private fun openInsideArchiveInNewTab(owner: FileTab, path: Path, selectName: String?): Boolean {
        val outer = owner.vfsStack.firstOrNull() ?: return false
        val archivePath = outer.parentPath
        val archiveName = archivePath.fileName?.toString()
        val levels = owner.vfsStack.toList()
        val depth = levels.indexOfLast { level ->
            level.vfs.root.fileSystem == path.fileSystem && runCatching { level.vfs.owns(path) }.getOrDefault(false)
        }
        if (depth >= 0) {
            val directory = vfsRelativePath(levels[depth].vfs, path).replace('\\', '/')
            val nestedArchives = (1..depth).map { vfsRelativePath(levels[it - 1].vfs, levels[it].parentPath).replace('\\', '/') }
            addNewTab(archivePath.parent ?: archivePath, archiveName) { tab ->
                tab.openArchive(archivePath, if (depth == 0) directory else "", selectName.takeIf { depth == 0 })
                for ((index, nested) in nestedArchives.withIndex()) {
                    if (tab.vfsStack.size != index + 1) break
                    val nestedPath = resolveEntryPath(tab.vfsStack.last().vfs.root, nested) ?: break
                    val last = index == nestedArchives.lastIndex
                    tab.openArchive(nestedPath, if (last) directory else "", selectName.takeIf { last })
                }
            }
        } else {
            addNewTab(archivePath.parent ?: archivePath, selectName = archiveName)
        }
        focusActiveTab()
        return true
    }

    fun openArchiveEntryInNewTab(archivePath: Path, entryPath: String, entryIsDirectory: Boolean) {
        val directory = if (entryIsDirectory) entryPath else entryPath.substringBeforeLast('/', "")
        val selectName = if (entryIsDirectory) null else entryPath.substringAfterLast('/')
        addNewTab(archivePath.parent ?: archivePath, archivePath.fileName?.toString()) { tab ->
            tab.openArchive(archivePath, directory, selectName)
        }
        focusActiveTab()
    }

    fun openSearchTab(criteria: FileSearchCriteria): SearchResultsPanel {
        val searchPanel = SearchResultsPanel(project, criteria)
        parentDisposable?.let { Disposer.register(it, searchPanel) }

        val plusIndex = tabbedPane.indexOfComponent(addTabPlaceholder)
        val insertIndex = if (plusIndex >= 0) plusIndex else tabbedPane.tabCount
        val title = searchTabTitle(criteria)
        tabbedPane.insertTab(title, AllIcons.Actions.Find, searchPanel, null, insertIndex)
        tabbedPane.setTabComponentAt(insertIndex, createSearchTabHeader(title, searchPanel))
        tabbedPane.selectedIndex = insertIndex
        searchPanel.onCriteriaChanged = { updateSearchTabTitle(searchPanel, searchTabTitle(it)) }

        searchPanel.startSearch()
        focusActiveTab()
        return searchPanel
    }

    internal fun closeSearchTab(searchPanel: SearchResultsPanel) {
        Disposer.dispose(searchPanel)
        val idx = tabbedPane.indexOfComponent(searchPanel)
        if (idx < 0) return
        tabbedPane.removeTabAt(idx)
        if (getRealTabCount() == 0) {
            addNewTab(initialPath)
        }
        focusActiveTab()
    }

    private fun searchTabTitle(criteria: FileSearchCriteria): String =
        "Search: ${criteria.namePattern ?: shownRootName(criteria) ?: criteria.rootPath.fileName ?: "Results"}"

    private fun shownRootName(criteria: FileSearchCriteria): String? =
        criteria.shownRoot?.trimEnd('/', '\\')?.substringAfterLast('/')?.substringAfterLast('\\')?.ifEmpty { null }

    private fun updateSearchTabTitle(searchPanel: SearchResultsPanel, title: String) {
        val index = tabbedPane.indexOfComponent(searchPanel)
        if (index < 0) return
        tabbedPane.setTitleAt(index, title)
        val label = (tabbedPane.getTabComponentAt(index) as? JPanel)?.getComponent(0) as? JLabel
        label?.text = title
    }

    private fun createSearchTabHeader(title: String, searchPanel: SearchResultsPanel): JPanel {
        val panel = JPanel(BorderLayout(4, 0))
        panel.isOpaque = false
        val label = JLabel(title)
        applyTabStyleToHeader(panel, label)
        panel.add(label, BorderLayout.CENTER)
        val closeButton = TabCloseButton { closeSearchTab(searchPanel) }
        panel.add(closeButton, BorderLayout.EAST)
        installHeaderForwarding(panel, label, closeButton)
        return panel
    }

    private fun addNewTab(
        path: Path,
        selectName: String? = null,
        tabState: FileManagerStateService.TabState? = null,
        insertIndex: Int? = null,
        afterNavigate: (suspend (FileTab) -> Unit)? = null,
    ) {
        val effectiveTabState = tabState ?: run {
            val active = getActiveTab() ?: return@run null
            if (active.viewMode != ViewMode.TABLE) return@run null
            active.saveTabState()
        }

        val fileTab = FileTab(
            project = project,
            initialPath = path,
            otherPanelPathProvider = { otherPanel?.getActiveTab()?.realFilesystemPath ?: otherPanelPathProvider() },
            onDirectoryChanged = { tab -> directoryChanged(tab) },
            onRefreshOtherPanel = { otherPanel?.refreshActiveTab(requestFocus = false) },
            otherPanelTabProvider = { otherPanel?.getActiveTab() },
        )
        parentDisposable?.let { Disposer.register(it, fileTab) }
        fileTab.onSelectionShown = { tab -> selectionShown(tab) }

        // Insert before the "+" tab (or at the caller-requested index, clamped)
        val plusIndex = tabbedPane.indexOfComponent(addTabPlaceholder)
        val maxInsert = if (plusIndex >= 0) plusIndex else tabbedPane.tabCount
        val resolvedInsertIndex = insertIndex?.coerceIn(0, maxInsert) ?: maxInsert
        tabbedPane.insertTab(path.fileName?.toString() ?: path.toString(), null, fileTab, null, resolvedInsertIndex)
        tabbedPane.setTabComponentAt(resolvedInsertIndex, createTabHeader(path.fileName?.toString() ?: path.toString(), fileTab))
        tabbedPane.selectedIndex = resolvedInsertIndex

        stateService?.let { svc ->
            fileTab.setStateService(svc)
            if (effectiveTabState != null) {
                fileTab.pendingTabState = effectiveTabState
                fileTab.showAllNestedFiles = tabState?.showAllNestedFiles == true
                try { fileTab.setViewMode(ViewMode.valueOf(effectiveTabState.viewMode)) } catch (_: Exception) {}
            }
        }

        val fileOps = project.service<FileOperationService>()
        fileOps.launch {
            fileTab.navigateTo(path, selectName = selectName)
            afterNavigate?.invoke(fileTab)
        }
    }

    private fun appendPlusTab() {
        tabbedPane.addTab("", addTabPlaceholder)
        val plusIndex = tabbedPane.indexOfComponent(addTabPlaceholder)
        tabbedPane.setTabComponentAt(plusIndex, NewTabButton { openNewTab() })
    }

    internal fun createTabHeader(title: String, fileTab: FileTab): JPanel {
        val panel = JPanel(BorderLayout(4, 0))
        panel.isOpaque = false

        val label = JLabel(title)
        label.icon = favoriteIconFor(fileTab.currentPath)
        applyTabStyleToHeader(panel, label)
        panel.add(label, BorderLayout.CENTER)

        val closeButton = TabCloseButton {
            val idx = tabbedPane.indexOfComponent(fileTab)
            if (idx >= 0) closeTab(idx)
        }
        panel.add(closeButton, BorderLayout.EAST)
        installHeaderForwarding(panel, label, closeButton)

        return panel
    }

    private fun installHeaderForwarding(panel: JPanel, label: JLabel, closeButton: TabCloseButton) {
        TabbedPaneMouseForwarder(tabbedPane, forwardButtons = true).install(panel, label)
        TabbedPaneMouseForwarder(tabbedPane, forwardButtons = false).install(closeButton)
    }

    private fun applyTabStyleToHeader(panel: JPanel, label: JLabel) {
        val settings = TurtleCommanderSettings.getInstance()
        val tabStyle = settings.state.styles.tabStyle
        val font = settings.getTabFont(defaultTabFont)
        if (font != null) label.font = font
        val fg = tabStyle.parsedFontColor()
        if (fg != null) label.foreground = fg
        val bg = tabStyle.parsedBackgroundColor()
        if (bg != null) {
            panel.isOpaque = true
            panel.background = bg
        }
    }

    fun containsTab(tab: FileTab): Boolean = tabbedPane.indexOfComponent(tab) >= 0

    internal fun tabIcon(tab: FileTab): Icon? = headerLabel(tab)?.icon

    private fun headerLabel(tab: FileTab): JLabel? {
        val index = tabbedPane.indexOfComponent(tab)
        if (index < 0) return null
        return (tabbedPane.getTabComponentAt(index) as? JPanel)?.getComponent(0) as? JLabel
    }

    private fun favoriteIconFor(path: Path): Icon? {
        val includeAncestors = TurtleCommanderSettings.getInstance().state.favoriteIconInSubdirectories
        return stateService?.favoriteFor(path, includeAncestors)?.let { favoriteIcon(it.color, it.icon) }
    }

    fun refreshTabIcons() {
        for (i in 0 until tabbedPane.tabCount) {
            val tab = tabbedPane.getComponentAt(i) as? FileTab ?: continue
            headerLabel(tab)?.icon = favoriteIconFor(tab.currentPath)
        }
    }

    fun addDirectoryChangeListener(listener: () -> Unit) {
        directoryChangeListeners.add(listener)
    }

    private fun directoryChanged(tab: FileTab) {
        updateTabTitle(tab)
        syncViewToggle()
        fireDirectoryChanged()
    }

    private fun fireDirectoryChanged() {
        for (listener in directoryChangeListeners) listener()
    }

    private fun updateTabTitle(tab: FileTab) {
        val index = tabbedPane.indexOfComponent(tab)
        if (index < 0) return
        val title = tab.tabTitle()
        tabbedPane.setTitleAt(index, title)

        val tabComponent = tabbedPane.getTabComponentAt(index)
        if (tabComponent is JPanel) {
            val label = tabComponent.getComponent(0)
            if (label is JLabel) {
                label.text = title
                label.icon = favoriteIconFor(tab.currentPath)
            }
        }
    }

    fun getActiveTab(): FileTab? {
        val selected = tabbedPane.selectedComponent
        if (selected === addTabPlaceholder) return null
        return selected as? FileTab
    }

    fun closeTab(tabIndex: Int) {
        val plusIndex = tabbedPane.indexOfComponent(addTabPlaceholder)
        val realTabCount = tabbedPane.tabCount - 1
        if (realTabCount <= 1) return
        if (tabIndex < 0 || tabIndex == plusIndex) return
        removeTabsAt(listOf(tabIndex))
        focusActiveTab()
    }

    /**
     * Push each index's state onto the closed-tab stack, then dispose and remove in descending
     * order so earlier removals don't shift later indices. Caller handles focus/selection.
     */
    private fun removeTabsAt(indices: List<Int>) {
        if (indices.isEmpty()) return
        for (idx in indices) rememberClosedTab(tabbedPane.getComponentAt(idx), idx)
        for (idx in indices.sortedDescending()) {
            val component = tabbedPane.getComponentAt(idx)
            // Disposer.dispose (rather than a direct dispose() call) also detaches the tab
            // from the tool window's disposable so it isn't re-disposed at project close.
            // Works the same for components that were never registered (tests).
            when (component) {
                is FileTab -> Disposer.dispose(component)
                is SearchResultsPanel -> Disposer.dispose(component)
            }
            tabbedPane.removeTabAt(idx)
        }
    }

    private fun rememberClosedTab(component: Component?, tabIndex: Int) {
        val fileTab = component as? FileTab ?: return
        closedTabs.addLast(ClosedTabEntry(fileTab.saveTabState(), tabIndex))
        while (closedTabs.size > closedTabsLimit) closedTabs.removeFirst()
    }

    fun hasClosedTabs(): Boolean = closedTabs.isNotEmpty()

    fun reopenLastClosedTab() {
        val entry = closedTabs.removeLastOrNull() ?: return
        val path = try { Path.of(entry.state.path) } catch (_: Exception) { null } ?: return
        val plusIndex = tabbedPane.indexOfComponent(addTabPlaceholder)
        val maxInsert = if (plusIndex >= 0) plusIndex else tabbedPane.tabCount
        val desiredIndex = entry.index.coerceIn(0, maxInsert)
        addNewTab(path, tabState = entry.state, insertIndex = desiredIndex)
        focusActiveTab()
    }

    fun getTabAt(index: Int): FileTab? = tabbedPane.getComponentAt(index) as? FileTab

    fun tabs(): List<FileTab> = (0 until tabbedPane.tabCount).mapNotNull { getTabAt(it) }

    fun getActiveTabIndex(): Int = tabbedPane.selectedIndex

    internal fun tabTitleAt(index: Int): String = tabbedPane.getTitleAt(index)

    internal fun tabHeaderAt(index: Int): java.awt.Component? = tabbedPane.getTabComponentAt(index)

    fun closeOtherTabs(tabIndex: Int) {
        val plusIndex = tabbedPane.indexOfComponent(addTabPlaceholder)
        if (tabIndex < 0 || tabIndex == plusIndex) return
        // Ascending order pushes the rightmost tab last → reopened first, restoring layout.
        removeTabsAt((0 until tabbedPane.tabCount).filter { it != tabIndex && it != plusIndex })
        focusActiveTab()
    }

    fun closeAllTabs() {
        val plusIndex = tabbedPane.indexOfComponent(addTabPlaceholder)
        val firstRealIndex = (0 until tabbedPane.tabCount).firstOrNull { it != plusIndex } ?: return
        removeTabsAt((0 until tabbedPane.tabCount).filter { it != firstRealIndex && it != plusIndex })
        focusActiveTab()
    }

    fun closeTabsToTheLeft(tabIndex: Int) {
        val plusIndex = tabbedPane.indexOfComponent(addTabPlaceholder)
        if (tabIndex <= 0 || tabIndex == plusIndex) return
        removeTabsAt((0 until tabIndex).filter { it != plusIndex })
        focusActiveTab()
    }

    fun closeTabsToTheRight(tabIndex: Int) {
        val plusIndex = tabbedPane.indexOfComponent(addTabPlaceholder)
        if (tabIndex < 0 || tabIndex == plusIndex) return
        removeTabsAt((tabIndex + 1 until tabbedPane.tabCount).filter { it != plusIndex })
        focusActiveTab()
    }

    fun duplicateTab(tabIndex: Int) {
        val plusIndex = tabbedPane.indexOfComponent(addTabPlaceholder)
        if (tabIndex < 0 || tabIndex == plusIndex) return
        val tab = tabbedPane.getComponentAt(tabIndex) as? FileTab ?: return
        val state = tab.saveTabState()
        if (tab.isInsideArchive) {
            val archivePath = tab.vfsStack.first().parentPath
            addNewTab(archivePath.parent ?: archivePath, selectName = archivePath.fileName?.toString(), tabState = state)
        } else {
            addNewTab(tab.currentPath, tabState = state)
        }
        focusActiveTab()
    }

    fun hasDuplicateTabs(tabIndex: Int): Boolean {
        val plusIndex = tabbedPane.indexOfComponent(addTabPlaceholder)
        if (tabIndex < 0 || tabIndex == plusIndex) return false
        val tab = tabbedPane.getComponentAt(tabIndex) as? FileTab ?: return false
        val path = tab.currentPath
        return (0 until tabbedPane.tabCount).any { idx ->
            if (idx == tabIndex || idx == plusIndex) return@any false
            val c = tabbedPane.getComponentAt(idx)
            c is FileTab && c.currentPath == path
        }
    }

    fun closeDuplicateTabs(tabIndex: Int) {
        val plusIndex = tabbedPane.indexOfComponent(addTabPlaceholder)
        if (tabIndex < 0 || tabIndex == plusIndex) return
        val keep = tabbedPane.getComponentAt(tabIndex) as? FileTab ?: return
        val keepPath = keep.currentPath
        removeTabsAt(
            (0 until tabbedPane.tabCount).filter { idx ->
                if (idx == tabIndex || idx == plusIndex) return@filter false
                val comp = tabbedPane.getComponentAt(idx)
                comp is FileTab && comp.currentPath == keepPath
            }
        )
        focusActiveTab()
    }

    fun getTabIndexAt(point: Point): Int {
        for (i in 0 until tabbedPane.tabCount) {
            val bounds = tabbedPane.getBoundsAt(i) ?: continue
            if (bounds.contains(point)) return i
        }
        return -1
    }

    fun getRealTabCount(): Int {
        return tabbedPane.tabCount - 1 // exclude "+" tab
    }

    fun selectNextTab() {
        val plusIndex = tabbedPane.indexOfComponent(addTabPlaceholder)
        val realCount = tabbedPane.tabCount - 1
        if (realCount <= 1) return
        var next = tabbedPane.selectedIndex + 1
        if (next >= plusIndex) next = 0
        tabbedPane.selectedIndex = next
        focusActiveTab()
    }

    fun selectPreviousTab() {
        val plusIndex = tabbedPane.indexOfComponent(addTabPlaceholder)
        val realCount = tabbedPane.tabCount - 1
        if (realCount <= 1) return
        var prev = tabbedPane.selectedIndex - 1
        if (prev < 0) prev = plusIndex - 1
        tabbedPane.selectedIndex = prev
        focusActiveTab()
    }

    fun applyFonts() {
        val settings = TurtleCommanderSettings.getInstance()

        // Apply tab font
        val tabFont = settings.getTabFont(defaultTabFont)
        val tabFontSize = settings.getTabFontSize()
        val tabStyle = settings.state.styles.tabStyle
        val plusIndex = tabbedPane.indexOfComponent(addTabPlaceholder)
        val effectiveTabFont = when {
            tabFont != null -> tabFont
            tabFontSize > 0 -> defaultTabFont.deriveFont(tabFontSize.toFloat())
            else -> defaultTabFont
        }
        tabbedPane.font = effectiveTabFont
        val tabFg = tabStyle.parsedFontColor()
        val tabBg = tabStyle.parsedBackgroundColor()
        tabbedPane.background = tabBg ?: defaultTabBg
        for (i in 0 until tabbedPane.tabCount) {
            val tabComponent = tabbedPane.getTabComponentAt(i)
            if (i == plusIndex) continue
            if (tabComponent is JPanel) {
                if (tabBg != null) {
                    tabComponent.isOpaque = true
                    tabComponent.background = tabBg
                } else {
                    tabComponent.isOpaque = false
                }
                val label = tabComponent.getComponent(0)
                if (label is JLabel) {
                    label.font = effectiveTabFont
                    if (tabFg != null) label.foreground = tabFg
                    else label.foreground = null  // inherit from parent/L&F
                }
            }
        }

        // Apply panel font to all file tabs
        for (i in 0 until tabbedPane.tabCount) {
            if (i == plusIndex) continue
            val tab = tabbedPane.getComponentAt(i) as? FileTab ?: continue
            tab.applyPanelFont()
        }
    }

    fun applyVisibilitySettings() {
        val plusIndex = tabbedPane.indexOfComponent(addTabPlaceholder)
        for (i in 0 until tabbedPane.tabCount) {
            if (i == plusIndex) continue
            val tab = tabbedPane.getComponentAt(i) as? FileTab ?: continue
            tab.applyVisibilitySettings()
        }
    }

    fun applyThumbnailSettings() {
        val plusIndex = tabbedPane.indexOfComponent(addTabPlaceholder)
        for (i in 0 until tabbedPane.tabCount) {
            if (i == plusIndex) continue
            val tab = tabbedPane.getComponentAt(i) as? FileTab ?: continue
            tab.applyThumbnailSettings()
        }
    }

    fun reSort() {
        val plusIndex = tabbedPane.indexOfComponent(addTabPlaceholder)
        for (i in 0 until tabbedPane.tabCount) {
            if (i == plusIndex) continue
            val tab = tabbedPane.getComponentAt(i) as? FileTab ?: continue
            tab.reSort()
        }
    }

    fun showDriveSelector() {
        hideQuickView()
        getActiveTab()?.showDriveSelector()
    }

    fun showQuickView() {
        if (quickView != null) return
        val source = otherPanel ?: return
        val view = QuickViewPanel(project) {
            hideQuickView()
            source.focusActiveTab()
        }
        parentDisposable?.let { Disposer.register(it, view) }
        quickView = view
        cardHost.add(view, CARD_QUICK_VIEW)
        cards.show(cardHost, CARD_QUICK_VIEW)
        source.quickViewWatcher = { view.show(source.quickViewEntry()) }
        view.show(source.quickViewEntry())
    }

    fun hideQuickView() {
        val view = quickView ?: return
        quickView = null
        otherPanel?.quickViewWatcher = null
        cards.show(cardHost, CARD_TABS)
        cardHost.remove(view)
        Disposer.dispose(view)
    }

    private fun quickViewEntry(): FileEntry? = getActiveTab()?.getSelectedEntry()?.takeUnless { it.isParentLink }

    private fun selectionShown(tab: FileTab) {
        if (tab === getActiveTab()) quickViewWatcher?.invoke()
    }

    private fun syncViewToggle() {
        val selected = tabbedPane.selectedComponent
        if (selected is SearchResultsPanel) {
            viewTogglePanel.isVisible = false
            return
        }
        viewTogglePanel.isVisible = true
        val tab = getActiveTab()
        when (tab?.viewMode) {
            ViewMode.LIST -> listViewButton.isSelected = true
            ViewMode.THUMBNAIL -> thumbnailViewButton.isSelected = true
            ViewMode.TREE -> treeViewButton.isSelected = true
            else -> tableViewButton.isSelected = true
        }
        nestedFilesButton.isSelected = tab?.showAllNestedFiles == true
    }

    internal var focusSearchPanel: (SearchResultsPanel) -> Unit = { it.requestTableFocus() }

    fun focusActiveTab() {
        hideQuickView()
        val selected = tabbedPane.selectedComponent
        if (selected is SearchResultsPanel) {
            focusSearchPanel(selected)
            return
        }
        activeViewComponent()?.requestFocusInWindow()
    }

    fun activeViewComponent(): JComponent? {
        val selected = tabbedPane.selectedComponent
        if (selected is SearchResultsPanel) return selected.table
        val tab = getActiveTab() ?: return null
        return tab.activeView.component
    }

    fun hasFocusInPanel(): Boolean {
        val selected = tabbedPane.selectedComponent
        if (selected is SearchResultsPanel) {
            return selected.hasTableFocus()
        }
        val tab = getActiveTab() ?: return false
        return tab.hasAnyViewFocus()
    }

    fun refreshActiveTab(requestFocus: Boolean = true) {
        getActiveTab()?.refresh(requestFocus = requestFocus)
    }

    fun refreshActiveTab(selectName: String, requestFocus: Boolean = true) {
        val tab = getActiveTab() ?: return
        val fileOps = project.service<FileOperationService>()
        fileOps.launch { tab.navigateTo(tab.currentPath, selectName = selectName, requestFocus = requestFocus) }
    }

    private companion object {
        const val CARD_TABS = "tabs"
        const val CARD_QUICK_VIEW = "quickView"
    }
}
