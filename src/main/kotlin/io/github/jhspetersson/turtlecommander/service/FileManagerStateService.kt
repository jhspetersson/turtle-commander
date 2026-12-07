package io.github.jhspetersson.turtlecommander.service

import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.project.Project
import com.intellij.ui.OnePixelSplitter
import com.intellij.util.messages.Topic
import com.intellij.util.xmlb.annotations.Attribute
import com.intellij.util.xmlb.annotations.Tag
import com.intellij.util.xmlb.annotations.XCollection
import io.github.jhspetersson.turtlecommander.settings.PanelLayout
import io.github.jhspetersson.turtlecommander.settings.TurtleCommanderSettings
import io.github.jhspetersson.turtlecommander.ui.CommandInputBar
import io.github.jhspetersson.turtlecommander.ui.FileManagerPanel
import io.github.jhspetersson.turtlecommander.ui.FileTab
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import java.awt.Component
import java.nio.file.Path
import javax.swing.SwingUtilities

interface FavoritesChangeListener {
    fun favoritesChanged()
}

@Service(Service.Level.PROJECT)
@State(
    name = "TurtleCommanderFileManager",
    storages = [Storage("turtleCommander.xml")],
    getStateRequiresEdt = true,
)
class FileManagerStateService(
    private val project: Project,
) : PersistentStateComponent<FileManagerStateService.FileManagerState> {

    private var myState = FileManagerState()

    var leftPanel: FileManagerPanel? = null
        private set
    var rightPanel: FileManagerPanel? = null
        private set
    private var splitter: OnePixelSplitter? = null
    private var swapSinglePanelCallback: (() -> Unit)? = null
    private var commandInputBar: CommandInputBar? = null

    fun registerPanels(left: FileManagerPanel, right: FileManagerPanel, split: OnePixelSplitter?) {
        leftPanel = left
        rightPanel = right
        splitter = split
        lastActivePanel = null
    }

    fun updateSplitter(split: OnePixelSplitter?) {
        splitter = split
    }

    fun setSwapSinglePanelCallback(cb: (() -> Unit)?) {
        swapSinglePanelCallback = cb
    }

    var lastActivePanel: FileManagerPanel? = null
        private set

    fun noteFocusOwner(component: Component?) {
        if (component == null) return
        listOfNotNull(leftPanel, rightPanel)
            .firstOrNull { !it.isQuickViewShown && SwingUtilities.isDescendingFrom(component, it) }
            ?.let { lastActivePanel = it }
    }

    internal var focusPanel: (FileManagerPanel) -> Unit = { it.focusActiveTab() }

    fun <T> restoringPanelFocus(block: () -> T): T {
        val panel = lastActivePanel
        try {
            return block()
        } finally {
            if (panel != null) {
                ApplicationManager.getApplication().invokeLater({ focusPanel(panel) }, ModalityState.nonModal(), project.disposed)
            }
        }
    }

    fun registerCommandInputBar(bar: CommandInputBar) {
        commandInputBar = bar
    }

    /** Show the bottom command line, targeting whichever panel is currently active. */
    fun activateCommandInput() {
        commandInputBar?.activate(getActivePanel())
    }

    /** Command-line history, oldest first. */
    fun getCommandHistory(): List<String> = myState.commandHistory.toList()

    /**
     * Record [command] as the most recent entry, de-duplicating and capping the history size.
     * No-op when the user has disabled command-history persistence in settings.
     */
    fun addCommandToHistory(command: String) {
        if (!TurtleCommanderSettings.getInstance().state.saveCommandHistory) return
        val trimmed = command.trim()
        if (trimmed.isEmpty()) return
        myState.commandHistory.remove(trimmed)
        myState.commandHistory.add(trimmed)
        while (myState.commandHistory.size > MAX_COMMAND_HISTORY) {
            myState.commandHistory.removeAt(0)
        }
    }

    /** Drop all recorded command-line history. */
    fun clearCommandHistory() {
        myState.commandHistory.clear()
    }

    override fun getState(): FileManagerState {
        leftPanel?.let { myState.leftPanel = it.saveState() }
        rightPanel?.let { myState.rightPanel = it.saveState() }
        splitter?.let { myState.splitProportion = it.proportion }
        return myState
    }

    override fun loadState(state: FileManagerState) {
        myState = state
    }

    class FileManagerState {
        var splitProportion: Float = 0.5f

        @Tag("leftPanel")
        var leftPanel: PanelState = PanelState()

        @Tag("rightPanel")
        var rightPanel: PanelState = PanelState()

        @XCollection
        var favoriteEntries: MutableList<FavoriteEntry> = mutableListOf()

        /** Most-recent-last history of commands run from the command line (`Ctrl+E`). */
        @XCollection(elementTypes = [String::class])
        var commandHistory: MutableList<String> = mutableListOf()

    }

    @Tag("favorite")
    class FavoriteEntry {
        @Attribute
        var path: String = ""
        @Attribute
        var color: String = ""

        /** Stable [io.github.jhspetersson.turtlecommander.settings.RuleIcons] key, or empty for the default folder icon. */
        @Attribute
        var icon: String = ""

        /** Required by XML deserializer */
        constructor()

        constructor(path: String, color: String = "", icon: String = "") {
            this.path = path
            this.color = color
            this.icon = icon
        }
    }

    @Tag("tab")
    class TabState {
        @Attribute var path: String = ""
        @Attribute var viewMode: String = "TABLE"
        var columnWidths: String = ""
        var columnOrder: String = ""
        var sortColumn: Int = -1
        var sortAscending: Boolean = true

        @Attribute var showAllNestedFiles: Boolean = false

        constructor()

        constructor(
            path: String,
            viewMode: String = "TABLE",
            columnWidths: String = "",
            columnOrder: String = "",
            sortColumn: Int = -1,
            sortAscending: Boolean = true,
            showAllNestedFiles: Boolean = false,
        ) {
            this.path = path
            this.viewMode = viewMode
            this.columnWidths = columnWidths
            this.columnOrder = columnOrder
            this.sortColumn = sortColumn
            this.sortAscending = sortAscending
            this.showAllNestedFiles = showAllNestedFiles
        }
    }

    @Tag("panel")
    class PanelState {
        @XCollection
        var tabs: MutableList<TabState> = mutableListOf()
        var selectedTabIndex: Int = 0
    }

    fun getActivePanel(): FileManagerPanel? {
        val left = leftPanel ?: return null
        val right = rightPanel ?: return null
        quickViewHost()?.otherPanel?.let { return it }
        return when {
            left.hasFocusInPanel() -> left
            right.hasFocusInPanel() -> right
            else -> commandInputBar?.takeIf { it.hasFieldFocus() }?.targetPanel?.takeIf { it === left || it === right }
                ?: lastActivePanel
                ?: right
        }
    }

    fun getActiveTab(): FileTab? {
        return getActivePanel()?.getActiveTab()
    }

    fun panelOf(tab: FileTab): FileManagerPanel? =
        listOfNotNull(leftPanel, rightPanel).firstOrNull { it.containsTab(tab) }

    fun onLocalFileContentChanged(path: Path) {
        for (panel in listOfNotNull(leftPanel, rightPanel)) {
            for (tab in panel.tabs()) tab.onFileContentChanged(path)
        }
    }

    fun addFavorite(path: String, color: String = "") {
        if (myState.favoriteEntries.none { it.path == path }) {
            myState.favoriteEntries.add(FavoriteEntry(path, color))
            fireFavoritesChanged()
        }
    }

    fun removeFavorite(path: String) {
        if (myState.favoriteEntries.removeAll { it.path == path }) {
            fireFavoritesChanged()
        }
    }

    fun getFavorites(): List<String> {
        return myState.favoriteEntries.map { it.path }
    }

    fun getFavoriteEntries(): List<FavoriteEntry> {
        return myState.favoriteEntries.toList()
    }

    fun favoriteFor(path: Path, includeAncestors: Boolean = false): FavoriteEntry? {
        val target = path.normalize()
        var best: FavoriteEntry? = null
        var bestDepth = -1
        for (entry in getFavoriteEntries()) {
            val favoritePath = runCatching { Path.of(entry.path).normalize() }.getOrNull() ?: continue
            if (favoritePath == target) return entry
            if (!includeAncestors || !target.startsWith(favoritePath)) continue
            val depth = favoritePath.nameCount
            if (depth > bestDepth) {
                best = entry
                bestDepth = depth
            }
        }
        return best
    }

    fun setFavoriteEntries(entries: List<FavoriteEntry>) {
        myState.favoriteEntries.clear()
        myState.favoriteEntries.addAll(entries)
        fireFavoritesChanged()
    }

    private fun fireFavoritesChanged() {
        project.messageBus.syncPublisher(FAVORITES_TOPIC).favoritesChanged()
    }

    companion object {
        val FAVORITES_TOPIC = Topic.create("TurtleCommanderFavorites", FavoritesChangeListener::class.java)
        private const val MAX_COMMAND_HISTORY = 50
    }

    fun isSinglePanelLayout(): Boolean =
        TurtleCommanderSettings.getInstance().state.panelLayout == PanelLayout.SINGLE.name

    fun panelForSearchResult(): FileManagerPanel? {
        val active = getActivePanel()
        if (isSinglePanelLayout()) return active
        return if (active === leftPanel) rightPanel else leftPanel
    }

    internal fun retargetCommandInput(bar: CommandInputBar) {
        if (quickViewHost() != null) return
        bar.switchTargetPanel()
        if (isSinglePanelLayout()) swapSinglePanelCallback?.invoke()
    }

    fun quickViewHost(): FileManagerPanel? = listOfNotNull(leftPanel, rightPanel).firstOrNull { it.isQuickViewShown }

    fun canToggleQuickView(): Boolean = quickViewHost() != null || (!isSinglePanelLayout() && getActivePanel()?.otherPanel != null)

    fun toggleQuickView() {
        val host = quickViewHost()
        if (host != null) {
            host.hideQuickView()
            host.otherPanel?.focusActiveTab()
            return
        }
        if (isSinglePanelLayout()) return
        getActivePanel()?.otherPanel?.showQuickView()
    }

    fun closeQuickView() {
        quickViewHost()?.hideQuickView()
    }

    fun switchToOtherPanel() {
        quickViewHost()?.otherPanel?.let {
            it.focusActiveTab()
            return
        }
        commandInputBar?.let {
            if (it.hasFieldFocus()) {
                retargetCommandInput(it)
                return
            }
        }
        val left = leftPanel ?: return
        val right = rightPanel ?: return
        val currentlyLeft = left.hasFocusInPanel()
        if (isSinglePanelLayout()) {
            swapSinglePanelCallback?.invoke()
        }
        if (currentlyLeft) right.focusActiveTab() else left.focusActiveTab()
    }
}
