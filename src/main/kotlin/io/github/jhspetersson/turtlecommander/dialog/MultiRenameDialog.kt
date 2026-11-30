package io.github.jhspetersson.turtlecommander.dialog
import java.awt.Color
import java.awt.FlowLayout

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.SystemInfo
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextField
import com.intellij.ui.table.JBTable
import com.intellij.util.ui.JBUI
import io.github.jhspetersson.turtlecommander.model.FileEntry
import io.github.jhspetersson.turtlecommander.operation.MultiRenameTemplate
import io.github.jhspetersson.turtlecommander.ui.installStandardContextMenu
import java.awt.BorderLayout
import java.awt.Component
import java.awt.Dimension
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.util.Locale
import javax.swing.JCheckBox
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.JSpinner
import javax.swing.JTable
import javax.swing.SpinnerNumberModel
import javax.swing.SwingUtilities
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener
import javax.swing.table.AbstractTableModel
import javax.swing.table.DefaultTableCellRenderer

private const val MAX_LISTED_DIRECTORIES = 5

class MultiRenameDialog(
    project: Project,
    private val entries: List<FileEntry>,
    private val allowPaths: Boolean = false,
) : DialogWrapper(project) {

    data class Result(val pairs: List<Pair<FileEntry, String>>)

    internal val nameField = JBTextField("[N]")
    private val extField = JBTextField("[E]")
    private val searchField = JBTextField("")
    private val replaceField = JBTextField("")
    private val regexCheck = JCheckBox("Regex", false)
    private val caseSensitiveCheck = JCheckBox("Case sensitive", true)
    private val useCurrentDateCheck = JCheckBox("Use current date for [Y][M][D][h][n][s]", false)
    private val caseCombo = ComboBox(CaseOption.entries.toTypedArray()).apply {
        selectedItem = CaseOption.UNCHANGED
    }
    private val counterStartSpinner = JSpinner(SpinnerNumberModel(1, Int.MIN_VALUE, Int.MAX_VALUE, 1))
    private val counterStepSpinner = JSpinner(SpinnerNumberModel(1, Int.MIN_VALUE, Int.MAX_VALUE, 1))
    private val counterWidthSpinner = JSpinner(SpinnerNumberModel(1, 1, 20, 1))

    private val tableModel = PreviewModel()
    private val table = JBTable(tableModel)

    internal val newDirectoriesLabel = JBLabel().apply { isVisible = false }
    private val probedPaths = HashMap<Path, Boolean>()

    internal var conflictRows: Set<Int> = emptySet()
        private set
    private var currentTargets: List<String> = emptyList()

    /**
     * Names already present in the entries' parent directories, case-folded where the
     * directory is case-insensitive.
     * Snapshotted once on a pooled thread: the conflict preview recomputes on every
     * keystroke, and probing `Files.exists` per row per keystroke on the EDT lags badly
     * on network shares. Until the snapshot lands, targets are optimistically treated as
     * free — the rename operation itself still fails (and rolls back) on a real clash.
     */
    @Volatile
    private var existingNames: Map<Path, Set<String>>? = null

    @Volatile
    private var caseInsensitiveDirs: Map<Path, Boolean>? = null

    private fun isCaseInsensitive(dir: Path?): Boolean =
        dir?.let { caseInsensitiveDirs?.get(it) } ?: (SystemInfo.isWindows || SystemInfo.isMac)

    private fun foldName(dir: Path?, name: String): String =
        if (isCaseInsensitive(dir)) name.lowercase(Locale.ROOT) else name

    var result: Result? = null
        private set

    init {
        title = "Multi-Rename"
        setOKButtonText("Rename")
        listOf(nameField, extField, searchField, replaceField).forEach { it.installStandardContextMenu() }
        wireLiveUpdate()
        init()
        recomputePreview()
        ApplicationManager.getApplication().executeOnPooledThread {
            val dirs = entries.mapNotNull { it.path.parent }.toSet()
            val caseFlags = dirs.associateWith { MultiRenameTemplate.isCaseInsensitiveDirectory(it) }
            val snapshot = dirs.associateWith { dir ->
                val fold = caseFlags.getValue(dir)
                try {
                    Files.newDirectoryStream(dir).use { stream ->
                        stream.mapNotNullTo(mutableSetOf()) { child ->
                            child.fileName?.toString()?.let { if (fold) it.lowercase(Locale.ROOT) else it }
                        }
                    }
                } catch (_: Exception) {
                    emptySet()
                }
            }
            SwingUtilities.invokeLater {
                caseInsensitiveDirs = caseFlags
                existingNames = snapshot
                recomputePreview()
            }
        }
    }

    override fun createCenterPanel(): JComponent {
        val root = JPanel(BorderLayout(0, 8)).apply {
            preferredSize = Dimension(780, 520)
        }
        root.add(buildControls(), BorderLayout.NORTH)
        root.add(buildPreview(), BorderLayout.CENTER)
        return root
    }

    private fun buildControls(): JComponent {
        val panel = JPanel(GridBagLayout())
        val gbc = GridBagConstraints().apply {
            fill = GridBagConstraints.HORIZONTAL
            insets = JBUI.insets(2, 4)
            gridy = 0
        }

        fun addRow(label: String, field: JComponent, second: Pair<String, JComponent>? = null) {
            gbc.gridx = 0; gbc.weightx = 0.0
            panel.add(JBLabel(label), gbc)
            gbc.gridx = 1; gbc.weightx = 1.0
            panel.add(field, gbc)
            if (second != null) {
                gbc.gridx = 2; gbc.weightx = 0.0
                panel.add(JBLabel(second.first), gbc)
                gbc.gridx = 3; gbc.weightx = 1.0
                panel.add(second.second, gbc)
            }
            gbc.gridy++
        }

        addRow("Name template:", nameField, "Extension template:" to extField)
        addRow("Search for:", searchField, "Replace with:" to replaceField)

        val flagsPanel = JPanel().apply {
            layout = FlowLayout(FlowLayout.LEFT, 8, 0)
            add(regexCheck)
            add(caseSensitiveCheck)
            add(JBLabel("   Case:"))
            add(caseCombo)
        }
        gbc.gridx = 0; gbc.gridwidth = 4; gbc.weightx = 1.0
        panel.add(flagsPanel, gbc)
        gbc.gridwidth = 1; gbc.gridy++

        val counterPanel = JPanel().apply {
            layout = FlowLayout(FlowLayout.LEFT, 8, 0)
            add(JBLabel("Counter — start:"))
            add(counterStartSpinner)
            add(JBLabel("step:"))
            add(counterStepSpinner)
            add(JBLabel("width:"))
            add(counterWidthSpinner)
            add(useCurrentDateCheck)
        }
        gbc.gridx = 0; gbc.gridwidth = 4
        panel.add(counterPanel, gbc)
        gbc.gridwidth = 1; gbc.gridy++

        val hint = JBLabel("<html><small>" +
            "[N]=name &nbsp; [N1-5]=chars 1..5 &nbsp; [N3-]=from 3 to end &nbsp; [N2,3]=3 chars from pos 2 &nbsp; [N-3]=3rd from end &nbsp; " +
            "[E]=extension &nbsp; [C]=counter &nbsp; [Y][M][D][h][n][s]=date/time &nbsp; " +
            "[P]=parent dir &nbsp; [G]=grandparent dir &nbsp; " +
            "[R5]=5 random digits &nbsp; [Ra5]/[RA5]/[RM5]=lower/upper/mixed letters &nbsp; " +
                $$"Regex replace supports $1, $2, …" +
            "</small></html>")
        gbc.gridx = 0; gbc.gridwidth = 4
        panel.add(hint, gbc)

        return panel
    }

    private fun buildPreview(): JComponent {
        table.setShowGrid(true)
        table.rowHeight += 2
        table.autoResizeMode = JBTable.AUTO_RESIZE_LAST_COLUMN
        val renderer = ConflictRenderer { conflictRows }
        for (col in 0 until table.columnCount) {
            table.columnModel.getColumn(col).cellRenderer = renderer
        }
        val scroll = JBScrollPane(table)
        val panel = JPanel(BorderLayout(0, 4))
        panel.add(JBLabel("Preview — conflicting rows are highlighted; rename is disabled while any conflict exists."), BorderLayout.NORTH)
        panel.add(scroll, BorderLayout.CENTER)
        panel.add(newDirectoriesLabel, BorderLayout.SOUTH)
        return panel
    }

    private fun wireLiveUpdate() {
        val docListener = object : DocumentListener {
            override fun insertUpdate(e: DocumentEvent?) = recomputePreview()
            override fun removeUpdate(e: DocumentEvent?) = recomputePreview()
            override fun changedUpdate(e: DocumentEvent?) = recomputePreview()
        }
        listOf(nameField, extField, searchField, replaceField).forEach { it.document.addDocumentListener(docListener) }
        listOf(regexCheck, caseSensitiveCheck, useCurrentDateCheck).forEach { it.addActionListener { recomputePreview() } }
        caseCombo.addActionListener { recomputePreview() }
        listOf(counterStartSpinner, counterStepSpinner, counterWidthSpinner).forEach {
            it.addChangeListener { recomputePreview() }
        }
    }

    private fun recomputePreview() {
        val options = MultiRenameTemplate.Options(
            nameTemplate = nameField.text,
            extensionTemplate = extField.text,
            search = searchField.text,
            replace = replaceField.text,
            regex = regexCheck.isSelected,
            caseSensitive = caseSensitiveCheck.isSelected,
            caseMode = (caseCombo.selectedItem as CaseOption).mode,
            counter = MultiRenameTemplate.CounterConfig(
                start = (counterStartSpinner.value as Number).toInt(),
                step = (counterStepSpinner.value as Number).toInt(),
                width = (counterWidthSpinner.value as Number).toInt(),
            ),
            useCurrentDate = useCurrentDateCheck.isSelected,
        )
        val inputs = entries.map { entry ->
            MultiRenameTemplate.Input.from(entry.path, entry.lastModified)
        }
        val targets = MultiRenameTemplate.render(inputs, options)
        val caseInsensitiveFs = entries.any { isCaseInsensitive(it.path.parent) }
        conflictRows = MultiRenameTemplate.detectConflicts(
            sources = entries.map { it.path },
            targetNames = targets,
            caseInsensitiveDuplicates = caseInsensitiveFs,
            allowPaths = allowPaths,
            existsOnDisk = { target ->
                val name = target.fileName?.toString() ?: return@detectConflicts false
                if (entries.none { it.path.parent == target.parent }) return@detectConflicts pathExists(target)
                val names = existingNames ?: return@detectConflicts false
                names[target.parent]?.contains(foldName(target.parent, name)) == true
            },
        )
        currentTargets = targets
        showNewDirectories(targets)
        tableModel.refresh(entries, targets)
        SwingUtilities.invokeLater { updateOkState() }
    }

    private fun pathExists(path: Path): Boolean =
        probedPaths.getOrPut(path) { Files.exists(path, LinkOption.NOFOLLOW_LINKS) }

    internal fun newDirectories(targets: List<String>): List<Path> {
        if (!allowPaths) return emptyList()
        val missing = LinkedHashSet<Path>()
        entries.forEachIndexed { i, entry ->
            if (i in conflictRows) return@forEachIndexed
            val target = MultiRenameTemplate.resolveTarget(entry.path, targets[i], allowPaths = true) ?: return@forEachIndexed
            if (target.parent == entry.path.parent) return@forEachIndexed
            val chain = generateSequence(target.parent) { it.parent }.takeWhile { !pathExists(it) }.toList()
            missing.addAll(chain.asReversed())
        }
        return missing.toList()
    }

    private fun showNewDirectories(targets: List<String>) {
        val directories = newDirectories(targets)
        newDirectoriesLabel.isVisible = directories.isNotEmpty()
        if (directories.isEmpty()) return
        val shown = directories.take(MAX_LISTED_DIRECTORIES).joinToString(", ")
        val more = if (directories.size > MAX_LISTED_DIRECTORIES) " and ${directories.size - MAX_LISTED_DIRECTORIES} more" else ""
        newDirectoriesLabel.text = "Directories to be created: $shown$more"
    }

    private fun updateOkState() {
        val anyChange = entries.indices.any { i -> currentTargets[i] != entries[i].name }
        isOKActionEnabled = conflictRows.isEmpty() && anyChange
    }

    override fun doOKAction() {
        val pairs = entries.zip(currentTargets).filter { (e, name) -> name != e.name }
        result = Result(pairs)
        super.doOKAction()
    }

    override fun getPreferredFocusedComponent() = nameField

    private class PreviewModel : AbstractTableModel() {
        private var sources: List<FileEntry> = emptyList()
        private var targets: List<String> = emptyList()

        fun refresh(sources: List<FileEntry>, targets: List<String>) {
            this.sources = sources
            this.targets = targets
            fireTableDataChanged()
        }

        override fun getRowCount(): Int = sources.size
        override fun getColumnCount(): Int = 2
        override fun getColumnName(column: Int): String = if (column == 0) "Old name" else "New name"
        override fun getValueAt(rowIndex: Int, columnIndex: Int): Any {
            return if (columnIndex == 0) sources[rowIndex].name else targets[rowIndex]
        }
        override fun isCellEditable(rowIndex: Int, columnIndex: Int): Boolean = false
    }

    private class ConflictRenderer(private val conflicts: () -> Set<Int>) : DefaultTableCellRenderer() {
        override fun getTableCellRendererComponent(
            table: JTable,
            value: Any?,
            isSelected: Boolean,
            hasFocus: Boolean,
            row: Int,
            column: Int,
        ): Component {
            val c = super.getTableCellRendererComponent(table, value, isSelected, hasFocus, row, column)
            val isConflict = row in conflicts()
            if (isConflict && !isSelected) {
                c.background = CONFLICT_BG
                c.foreground = CONFLICT_FG
            } else if (!isSelected) {
                c.background = table.background
                c.foreground = table.foreground
            }
            return c
        }

        companion object {
            private val CONFLICT_BG = JBColor(Color(0xFF, 0xD0, 0xD0), Color(0x5A, 0x2C, 0x2C))
            private val CONFLICT_FG = JBColor(Color(0x80, 0x00, 0x00), Color(0xFF, 0xC0, 0xC0))
        }
    }

    enum class CaseOption(val mode: MultiRenameTemplate.CaseMode, val label: String) {
        UNCHANGED(MultiRenameTemplate.CaseMode.UNCHANGED, "Unchanged"),
        UPPER(MultiRenameTemplate.CaseMode.UPPER, "UPPER"),
        LOWER(MultiRenameTemplate.CaseMode.LOWER, "lower"),
        FIRST_UPPER(MultiRenameTemplate.CaseMode.FIRST_UPPER, "First capital"),
        EVERY_WORD_UPPER(MultiRenameTemplate.CaseMode.EVERY_WORD_UPPER, "Every Word Cap");

        override fun toString(): String = label
    }
}
