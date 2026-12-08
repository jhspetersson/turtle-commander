package io.github.jhspetersson.turtlecommander.dialog

import com.intellij.diff.DiffDialogHints
import com.intellij.diff.DiffManager
import com.intellij.diff.requests.SimpleDiffRequest
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.platform.ide.progress.runWithModalProgressBlocking
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.table.JBTable
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import io.github.jhspetersson.turtlecommander.action.archiveFileBytes
import io.github.jhspetersson.turtlecommander.action.diffContentOf
import io.github.jhspetersson.turtlecommander.operation.CompareOptions
import io.github.jhspetersson.turtlecommander.operation.DirectoryComparison
import io.github.jhspetersson.turtlecommander.operation.SyncAction
import io.github.jhspetersson.turtlecommander.operation.SyncCopy
import io.github.jhspetersson.turtlecommander.operation.SyncFile
import io.github.jhspetersson.turtlecommander.operation.SyncItem
import io.github.jhspetersson.turtlecommander.operation.SyncState
import io.github.jhspetersson.turtlecommander.operation.compareDirectories
import io.github.jhspetersson.turtlecommander.operation.resolveRelative
import io.github.jhspetersson.turtlecommander.util.DateTimeFormatters
import io.github.jhspetersson.turtlecommander.util.fileErrorMessage
import io.github.jhspetersson.turtlecommander.util.formatSize
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.awt.BorderLayout
import java.awt.Component
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.nio.file.Path
import java.util.concurrent.CancellationException
import javax.swing.AbstractAction
import javax.swing.BoxLayout
import javax.swing.JButton
import javax.swing.JCheckBox
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.JTable
import javax.swing.KeyStroke
import javax.swing.SwingConstants
import javax.swing.table.AbstractTableModel
import javax.swing.table.DefaultTableCellRenderer

internal class SyncSide(val root: Path, val shownPath: String, val writable: Boolean)

internal class SyncRow(val item: SyncItem, var action: SyncAction)

internal class SyncTableModel(private val left: SyncSide, private val right: SyncSide) : AbstractTableModel() {

    private var rows: List<SyncRow> = emptyList()
    private var shown: List<SyncRow> = emptyList()

    var showEqual = false
        set(value) {
            field = value
            refilter()
        }

    fun setItems(items: List<SyncItem>) {
        rows = items.map { item -> SyncRow(item, item.defaultAction.takeIf { allows(item, it) } ?: SyncAction.NONE) }
        refilter()
    }

    fun rowAt(index: Int): SyncRow = shown[index]

    fun allows(item: SyncItem, action: SyncAction): Boolean {
        if (action == SyncAction.NONE) return true
        if (item.state == SyncState.CONFLICT || item.state == SyncState.EQUAL) return false
        return if (action == SyncAction.COPY_TO_RIGHT) item.left != null && right.writable else item.right != null && left.writable
    }

    fun setAction(indices: IntArray, action: SyncAction) {
        for (index in indices) {
            val row = shown.getOrNull(index) ?: continue
            if (!allows(row.item, action)) continue
            row.action = action
            fireTableRowsUpdated(index, index)
        }
    }

    fun cycleAction(indices: IntArray) {
        for (index in indices) {
            val row = shown.getOrNull(index) ?: continue
            val start = CYCLE.indexOf(row.action)
            row.action = (1..CYCLE.size).map { CYCLE[(start + it) % CYCLE.size] }.first { allows(row.item, it) }
            fireTableRowsUpdated(index, index)
        }
    }

    fun count(action: SyncAction): Int = rows.count { it.action == action }

    fun count(state: SyncState): Int = rows.count { it.item.state == state }

    fun plannedCopies(): List<SyncCopy> = rows.mapNotNull { row ->
        val item = row.item
        when (row.action) {
            SyncAction.COPY_TO_RIGHT -> item.left?.let { SyncCopy(it, item.right?.path ?: resolveRelative(right.root, item.relativePath), item.right) }
            SyncAction.COPY_TO_LEFT -> item.right?.let { SyncCopy(it, item.left?.path ?: resolveRelative(left.root, item.relativePath), item.left) }
            SyncAction.NONE -> null
        }
    }

    private fun refilter() {
        shown = if (showEqual) rows else rows.filter { it.item.state != SyncState.EQUAL }
        fireTableDataChanged()
    }

    override fun getRowCount(): Int = shown.size

    override fun getColumnCount(): Int = COLUMNS.size

    override fun getColumnName(column: Int): String = COLUMNS[column]

    override fun getValueAt(rowIndex: Int, columnIndex: Int): Any {
        val row = shown[rowIndex]
        return when (columnIndex) {
            COLUMN_NAME -> row.item.relativePath
            COLUMN_LEFT_SIZE -> sizeOf(row.item.left)
            COLUMN_LEFT_DATE -> dateOf(row.item.left)
            COLUMN_ACTION -> row
            COLUMN_RIGHT_SIZE -> sizeOf(row.item.right)
            else -> dateOf(row.item.right)
        }
    }

    private fun sizeOf(file: SyncFile?): String = file?.let { formatSize(it.size) }.orEmpty()

    private fun dateOf(file: SyncFile?): String = file?.let { DateTimeFormatters.format(it.modified.toMillis()) }.orEmpty()

    companion object {
        const val COLUMN_NAME = 0
        const val COLUMN_LEFT_SIZE = 1
        const val COLUMN_LEFT_DATE = 2
        const val COLUMN_ACTION = 3
        const val COLUMN_RIGHT_SIZE = 4
        private val COLUMNS = listOf("Name", "Left Size", "Left Date", "", "Right Size", "Right Date")
        private val CYCLE = listOf(SyncAction.COPY_TO_RIGHT, SyncAction.COPY_TO_LEFT, SyncAction.NONE)
    }
}

internal fun syncActionSymbol(row: SyncRow): String = when (row.action) {
    SyncAction.COPY_TO_RIGHT -> "→"
    SyncAction.COPY_TO_LEFT -> "←"
    SyncAction.NONE -> when (row.item.state) {
        SyncState.EQUAL -> "="
        SyncState.CONFLICT -> "!"
        else -> "≠"
    }
}

internal fun syncStateText(state: SyncState): String = when (state) {
    SyncState.LEFT_ONLY -> "Only in the left folder"
    SyncState.RIGHT_ONLY -> "Only in the right folder"
    SyncState.LEFT_NEWER -> "Newer in the left folder"
    SyncState.RIGHT_NEWER -> "Newer in the right folder"
    SyncState.DIFFERENT -> "Different, and neither one is newer"
    SyncState.EQUAL -> "Equal"
    SyncState.CONFLICT -> "Cannot be synchronized: a file faces a folder, or two names differ only in case"
}

internal class SynchronizeDialog(
    private val project: Project,
    private val left: SyncSide,
    private val right: SyncSide,
) : DialogWrapper(project) {

    internal val model = SyncTableModel(left, right)
    internal val table = JBTable(model)
    private val subfoldersCheck = JCheckBox("Subfolders", true)
    private val byContentCheck = JCheckBox("By content", false)
    private val ignoreDateCheck = JCheckBox("Ignore date", false)
    private val showEqualCheck = JCheckBox("Show equal files", false)
    private val compareButton = JButton("Compare")
    private val statusLabel = JBLabel(NOT_COMPARED)
    private var compared = false
    private var unreadCount = 0

    internal val statusText: String get() = statusLabel.text

    internal var comparer: (CompareOptions) -> DirectoryComparison? = ::compareUnderProgress

    init {
        title = "Synchronize Directories"
        setOKButtonText("Synchronize")
        init()
        updateState()
    }

    internal fun plannedCopies(): List<SyncCopy> = model.plannedCopies()

    internal fun compare(options: CompareOptions = currentOptions()) {
        val result = comparer(options) ?: return
        model.setItems(result.items)
        statusLabel.toolTipText = result.problems.takeIf { it.isNotEmpty() }
            ?.let { problems -> problems.take(MAX_SHOWN_PROBLEMS).joinToString("<br>", "<html>", "</html>") { escape(it) } }
        compared = true
        unreadCount = result.problems.size
        updateState()
    }

    private fun currentOptions() = CompareOptions(
        subfolders = subfoldersCheck.isSelected,
        byContent = byContentCheck.isSelected,
        ignoreDate = ignoreDateCheck.isSelected,
    )

    private fun compareUnderProgress(options: CompareOptions): DirectoryComparison? = try {
        runWithModalProgressBlocking(project, "Comparing folders…") {
            withContext(Dispatchers.IO) {
                compareDirectories(left.root, right.root, options) { ensureActive() }
            }
        }
    } catch (_: CancellationException) {
        null
    }

    private fun updateState() {
        isOKActionEnabled = model.count(SyncAction.COPY_TO_RIGHT) + model.count(SyncAction.COPY_TO_LEFT) > 0
        if (!compared) return
        val parts = mutableListOf(
            "${model.count(SyncAction.COPY_TO_RIGHT)} to the right",
            "${model.count(SyncAction.COPY_TO_LEFT)} to the left",
            "${model.count(SyncState.EQUAL)} equal",
            "${model.count(SyncAction.NONE) - model.count(SyncState.EQUAL)} skipped",
        )
        if (unreadCount > 0) parts += "$unreadCount could not be read"
        statusLabel.text = parts.joinToString(", ")
    }

    override fun createCenterPanel(): JComponent {
        val paths = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            add(pathLabel("Left", left))
            add(pathLabel("Right", right))
        }
        val options = JPanel(FlowLayout(FlowLayout.LEFT, 8, 4)).apply {
            alignmentX = JComponent.LEFT_ALIGNMENT
            add(subfoldersCheck)
            add(byContentCheck)
            add(ignoreDateCheck)
            add(compareButton)
        }
        paths.add(options)
        compareButton.addActionListener { compare() }
        showEqualCheck.addActionListener { model.showEqual = showEqualCheck.isSelected }

        val rowButtons = JPanel(FlowLayout(FlowLayout.LEFT, 8, 4)).apply {
            add(rowButton("Copy to Right") { model.setAction(table.selectedRows, SyncAction.COPY_TO_RIGHT) })
            add(rowButton("Copy to Left") { model.setAction(table.selectedRows, SyncAction.COPY_TO_LEFT) })
            add(rowButton("Skip") { model.setAction(table.selectedRows, SyncAction.NONE) })
            add(rowButton("Show Differences") { showDifferences() })
            add(showEqualCheck)
        }
        val south = JPanel(BorderLayout()).apply {
            add(rowButtons, BorderLayout.NORTH)
            add(statusLabel.apply { border = JBUI.Borders.empty(2, 8) }, BorderLayout.SOUTH)
        }
        setUpTable()
        return JPanel(BorderLayout(0, 4)).apply {
            preferredSize = Dimension(JBUI.scale(900), JBUI.scale(520))
            add(paths, BorderLayout.NORTH)
            add(JBScrollPane(table), BorderLayout.CENTER)
            add(south, BorderLayout.SOUTH)
        }
    }

    private fun pathLabel(side: String, shown: SyncSide): JComponent {
        val note = if (shown.writable) "" else "  (read-only)"
        return JBLabel("$side: ${shown.shownPath}$note").apply {
            alignmentX = JComponent.LEFT_ALIGNMENT
            border = JBUI.Borders.empty(2, 8)
        }
    }

    private fun rowButton(text: String, action: () -> Unit): JButton = JButton(text).apply {
        addActionListener {
            action()
            updateState()
        }
    }

    private fun setUpTable() {
        table.setShowGrid(false)
        table.columnModel.getColumn(SyncTableModel.COLUMN_NAME).preferredWidth = JBUI.scale(380)
        table.columnModel.getColumn(SyncTableModel.COLUMN_ACTION).apply {
            maxWidth = JBUI.scale(40)
            cellRenderer = ActionRenderer()
        }
        val sizes = DefaultTableCellRenderer().apply { horizontalAlignment = SwingConstants.RIGHT }
        table.columnModel.getColumn(SyncTableModel.COLUMN_LEFT_SIZE).cellRenderer = sizes
        table.columnModel.getColumn(SyncTableModel.COLUMN_RIGHT_SIZE).cellRenderer = sizes
        table.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                val row = table.rowAtPoint(e.point)
                if (row < 0) return
                if (table.columnAtPoint(e.point) == SyncTableModel.COLUMN_ACTION) {
                    model.cycleAction(intArrayOf(row))
                    updateState()
                } else if (e.clickCount == 2) {
                    showDifferences()
                }
            }
        })
        table.getInputMap(JComponent.WHEN_FOCUSED).put(KeyStroke.getKeyStroke(KeyEvent.VK_SPACE, 0), CYCLE_KEY)
        table.actionMap.put(CYCLE_KEY, object : AbstractAction() {
            override fun actionPerformed(e: java.awt.event.ActionEvent) {
                model.cycleAction(table.selectedRows)
                updateState()
            }
        })
    }

    private fun showDifferences() {
        val row = table.selectedRow.takeIf { it >= 0 }?.let { model.rowAt(it) } ?: return
        val leftFile = row.item.left ?: return
        val rightFile = row.item.right ?: return
        val bytes = try {
            runWithModalProgressBlocking(project, "Reading files…") {
                withContext(Dispatchers.IO) { archiveFileBytes(leftFile.path) to archiveFileBytes(rightFile.path) }
            }
        } catch (_: CancellationException) {
            return
        } catch (e: Exception) {
            Messages.showErrorDialog(contentPanel, "Cannot compare files: ${fileErrorMessage(e)}", title)
            return
        }
        val name = row.item.relativePath.substringAfterLast('/')
        val leftContent = diffContentOf(project, name, leftFile.path, bytes.first) ?: return
        val rightContent = diffContentOf(project, name, rightFile.path, bytes.second) ?: return
        val request = SimpleDiffRequest(row.item.relativePath, leftContent, rightContent, left.shownPath, right.shownPath)
        DiffManager.getInstance().showDiff(project, request, DiffDialogHints.MODAL)
    }

    override fun getPreferredFocusedComponent(): JComponent = compareButton

    private fun escape(text: String): String = text.replace("&", "&amp;").replace("<", "&lt;")

    private class ActionRenderer : DefaultTableCellRenderer() {
        override fun getTableCellRendererComponent(
            table: JTable, value: Any?, isSelected: Boolean, hasFocus: Boolean, row: Int, column: Int,
        ): Component {
            val syncRow = value as? SyncRow
            super.getTableCellRendererComponent(table, syncRow?.let { syncActionSymbol(it) }.orEmpty(), isSelected, hasFocus, row, column)
            horizontalAlignment = SwingConstants.CENTER
            toolTipText = syncRow?.let { syncStateText(it.item.state) }
            if (!isSelected && syncRow != null) {
                foreground = when {
                    syncRow.action == SyncAction.COPY_TO_RIGHT -> TO_RIGHT_COLOR
                    syncRow.action == SyncAction.COPY_TO_LEFT -> TO_LEFT_COLOR
                    syncRow.item.state == SyncState.EQUAL -> UIUtil.getContextHelpForeground()
                    else -> JBColor.RED
                }
            }
            return this
        }
    }

    private companion object {
        const val NOT_COMPARED = "Press Compare to list the differences"
        const val MAX_SHOWN_PROBLEMS = 20
        const val CYCLE_KEY = "TurtleCommander.cycleSyncAction"
        val TO_RIGHT_COLOR = JBColor(0x2E7D32, 0x6FBF73)
        val TO_LEFT_COLOR = JBColor(0x1565C0, 0x6EA8E8)
    }
}
