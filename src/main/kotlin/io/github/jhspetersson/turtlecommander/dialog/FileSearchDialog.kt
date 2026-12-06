package io.github.jhspetersson.turtlecommander.dialog

import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.ValidationInfo
import com.intellij.openapi.util.SystemInfo
import com.intellij.ui.TextFieldWithStoredHistory
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBTextField
import com.intellij.util.ui.JBUI
import io.github.jhspetersson.turtlecommander.settings.TurtleCommanderSettings
import io.github.jhspetersson.turtlecommander.ui.installStandardContextMenu
import io.github.jhspetersson.turtlecommander.util.PermissionFlag
import io.github.jhspetersson.turtlecommander.util.SizeUnits
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path
import java.time.DateTimeException
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.*
import javax.swing.*

data class FileSearchCriteria(
    val rootPath: Path,
    val namePattern: String?,
    val namePatternMode: NamePatternMode,
    val caseSensitive: Boolean = false,
    val resultKind: ResultKind = ResultKind.ALL,
    val contentPattern: String? = null,
    val contentCaseSensitive: Boolean = false,
    val sizeFilter: SizeFilter?,
    val creationDateFilter: DateFilter?,
    val modificationDateFilter: DateFilter?,
    val ownerPattern: String? = null,
    val groupPattern: String? = null,
    val permissionsFilter: PermissionsFilter? = null,
    val symlinkFilter: SymlinkSearchFilter = SymlinkSearchFilter.ANY,
    val shownRoot: String? = null,
) {
    fun shownPath(path: Path): String {
        val shown = shownRoot ?: return path.toString()
        val below = runCatching { path.takeIf { it.startsWith(rootPath) }?.let { rootPath.relativize(it) } }.getOrNull()
            ?: return path.toString()
        val names = below.map { it.toString() }.filter { it.isNotEmpty() }
        if (names.isEmpty()) return shown
        val separator = if (shown.contains('\\')) "\\" else "/"
        return shown.trimEnd('/', '\\') + separator + names.joinToString(separator)
    }
}

/** Whether a search includes, requires, or excludes symbolic links. */
enum class SymlinkSearchFilter { ANY, ONLY, EXCLUDE }

enum class NamePatternMode { GLOB, REGEXP }

enum class ResultKind { ALL, FILES, DIRS }

data class PermissionsFilter(
    val mode: PermissionsFilterMode,
    val flags: Set<PermissionFlag>,
)

enum class PermissionsFilterMode { EXACT_MATCH, ALL_OF, ANY_OF, NONE_OF }

data class SizeFilter(
    val mode: SizeFilterMode,
    val sizeBytes: Long,
    val sizeBytes2: Long?,
)

enum class SizeFilterMode { MORE_THAN, APPROX_EQUAL, LESS_THAN, IN_BETWEEN }

data class DateFilter(
    val mode: DateFilterMode,
    val startMillis: Long,
    val endMillis: Long,
    val startMillis2: Long?,
    val endMillis2: Long?,
    val text1: String,
    val text2: String?,
)

enum class DateFilterMode { EARLIER, APPROX_EQUAL, LATER, IN_BETWEEN }

class FileSearchDialog(
    project: Project,
    private val initialRoot: Path,
    initialCriteria: FileSearchCriteria? = null,
    private val shownRoot: String? = initialCriteria?.shownRoot,
) : DialogWrapper(project) {

    companion object {
        private const val CONTENT_HISTORY_KEY = "TurtleCommander.contentSearchHistory"

        internal fun parseDateRange(text: String): Pair<Long, Long>? {
            if (text.isBlank()) return null
            val parts = DATE_RANGE_PATTERN.matchEntire(text)?.groupValues?.drop(1)?.filter { it.isNotEmpty() }?.map { it.toInt() }
                ?: return null
            return try {
                val start = LocalDateTime.of(
                    parts[0],
                    parts.getOrElse(1) { 1 },
                    parts.getOrElse(2) { 1 },
                    parts.getOrElse(3) { 0 },
                    parts.getOrElse(4) { 0 },
                )
                val end = when (parts.size) {
                    1 -> start.plusYears(1)
                    2 -> start.plusMonths(1)
                    3 -> start.plusDays(1)
                    else -> start.plusMinutes(1)
                }
                val zone = ZoneId.systemDefault()
                Pair(start.atZone(zone).toInstant().toEpochMilli(), end.atZone(zone).toInstant().toEpochMilli() - 1)
            } catch (_: DateTimeException) {
                null
            }
        }

        private val DATE_RANGE_PATTERN = Regex("([0-9]{4})(?:-([0-9]{1,2})(?:-([0-9]{1,2})(?: ([0-9]{1,2}):([0-9]{2}))?)?)?")
    }

    private val initialRootText = shownRoot ?: initialRoot.toString()

    internal val rootField = JBTextField(initialRootText)

    private val nameCheckBox = JCheckBox("Search by name", initialCriteria == null || initialCriteria.namePattern != null)
    private val nameCombo = ComboBox<String>().apply {
        isEditable = true
        val regexp = initialCriteria?.namePatternMode == NamePatternMode.REGEXP
        val history = TurtleCommanderSettings.getInstance().getNameSearchHistory(regexp)
        val initialPattern = initialCriteria?.namePattern ?: if (regexp) ".*" else "*"
        val items = linkedSetOf(initialPattern)
        items.addAll(history)
        model = DefaultComboBoxModel(items.toTypedArray())
        selectedItem = initialPattern
    }
    private val nameEditor: JTextField get() = nameCombo.editor.editorComponent as JTextField
    private val nameText: String get() = (nameCombo.editor.item as? String ?: "").trim()
    private val globRadio = JRadioButton("Glob", initialCriteria?.namePatternMode != NamePatternMode.REGEXP)
    private val regexpRadio = JRadioButton("Regexp", initialCriteria?.namePatternMode == NamePatternMode.REGEXP)
    private val caseSensitiveCheckBox = JCheckBox("Case sensitive", initialCriteria?.caseSensitive == true)
    private val resultKindAllRadio = JRadioButton("All", initialCriteria?.resultKind != ResultKind.FILES && initialCriteria?.resultKind != ResultKind.DIRS)
    private val resultKindFilesRadio = JRadioButton("Files", initialCriteria?.resultKind == ResultKind.FILES)
    private val resultKindDirsRadio = JRadioButton("Dirs", initialCriteria?.resultKind == ResultKind.DIRS)
    private val symlinkFilterCombo = ComboBox(arrayOf("Any", "Only symlinks", "Exclude symlinks")).apply {
        selectedIndex = when (initialCriteria?.symlinkFilter) {
            SymlinkSearchFilter.ONLY -> 1
            SymlinkSearchFilter.EXCLUDE -> 2
            else -> 0
        }
    }

    private val contentCheckBox = JCheckBox("Search by content", initialCriteria?.contentPattern != null)
    private val contentField = TextFieldWithStoredHistory(CONTENT_HISTORY_KEY).apply {
        setHistorySize(10)
        text = initialCriteria?.contentPattern ?: ""
    }
    private val contentEditor: JTextField get() = contentField.textEditor
    private val contentText: String get() = contentField.text.orEmpty().trim()
    private val contentCaseSensitiveCheckBox = JCheckBox("Case sensitive", initialCriteria?.contentCaseSensitive == true)

    private val sizeCheckBox = JCheckBox("Search by size", initialCriteria?.sizeFilter != null)
    private val sizeModeCombo = ComboBox(DefaultComboBoxModel(arrayOf("More than", "Approximately equal", "Less than", "In between"))).apply {
        initialCriteria?.sizeFilter?.let { selectedIndex = it.mode.ordinal }
    }
    private val initialSize = initialCriteria?.sizeFilter?.let { SizeUnits.rangeToUnit(it.sizeBytes, it.sizeBytes2) }
    private val sizeField1 = JBTextField(10).apply {
        initialSize?.let { text = it.first }
    }
    private val sizeField2 = JBTextField(10).apply {
        initialSize?.second?.let { text = it }
    }
    private val sizeUnitCombo = ComboBox(DefaultComboBoxModel(SizeUnits.COMBO_UNITS)).apply {
        selectedItem = initialSize?.third ?: "MB"
    }
    private val sizeField2Label = JBLabel("and")

    private val creationDateCheckBox = JCheckBox("Search by creation date", initialCriteria?.creationDateFilter != null)
    private val creationDateModeCombo = ComboBox(DefaultComboBoxModel(arrayOf("Earlier than", "Approximately equal", "Later than", "In between"))).apply {
        initialCriteria?.creationDateFilter?.let { selectedIndex = it.mode.ordinal }
    }
    private val creationDateField1 = JBTextField(16).apply {
        emptyText.text = "yyyy[-MM[-dd[ HH:mm]]]"
        initialCriteria?.creationDateFilter?.let { text = it.text1 }
    }
    private val creationDateField2 = JBTextField(16).apply {
        emptyText.text = "yyyy[-MM[-dd[ HH:mm]]]"
        initialCriteria?.creationDateFilter?.text2?.let { text = it }
    }
    private val creationDateField2Label = JBLabel("and")

    private val modificationDateCheckBox = JCheckBox("Search by modification date", initialCriteria?.modificationDateFilter != null)
    private val modificationDateModeCombo = ComboBox(DefaultComboBoxModel(arrayOf("Earlier than", "Approximately equal", "Later than", "In between"))).apply {
        initialCriteria?.modificationDateFilter?.let { selectedIndex = it.mode.ordinal }
    }
    private val modificationDateField1 = JBTextField(16).apply {
        emptyText.text = "yyyy[-MM[-dd[ HH:mm]]]"
        initialCriteria?.modificationDateFilter?.let { text = it.text1 }
    }
    private val modificationDateField2 = JBTextField(16).apply {
        emptyText.text = "yyyy[-MM[-dd[ HH:mm]]]"
        initialCriteria?.modificationDateFilter?.text2?.let { text = it }
    }
    private val modificationDateField2Label = JBLabel("and")

    private val ownerCheckBox = JCheckBox("Search by owner", initialCriteria?.ownerPattern != null)
    private val ownerField = JBTextField(initialCriteria?.ownerPattern ?: "")

    private val groupCheckBox = JCheckBox("Search by group", initialCriteria?.groupPattern != null)
    private val groupField = JBTextField(initialCriteria?.groupPattern ?: "")

    private val isHostWindows: Boolean = SystemInfo.isWindows
    private val permissionFlagsForOs: List<PermissionFlag> =
        if (isHostWindows) PermissionFlag.DOS_FLAGS else PermissionFlag.POSIX_FLAGS
    private val permissionsCheckBox = JCheckBox("Search by permissions", initialCriteria?.permissionsFilter != null)
    private val permissionsModeCombo = ComboBox(DefaultComboBoxModel(arrayOf("Exact match", "All of", "Any of", "None of"))).apply {
        initialCriteria?.permissionsFilter?.let { selectedIndex = it.mode.ordinal }
    }
    private val permissionFlagCheckBoxes: Map<PermissionFlag, JCheckBox> = permissionFlagsForOs.associateWith { flag ->
        JCheckBox(permissionLabel(flag), initialCriteria?.permissionsFilter?.flags?.contains(flag) == true)
    }

    init {
        title = "Search Files"
        setOKButtonText("Search")

        listOf(
            rootField, sizeField1, sizeField2,
            creationDateField1, creationDateField2,
            modificationDateField1, modificationDateField2,
            ownerField, groupField,
        ).forEach { it.installStandardContextMenu() }
        nameEditor.installStandardContextMenu()
        contentEditor.installStandardContextMenu()

        init()

        setupEnabling()
        setupSizeInBetween()
        setupDateInBetween()
        setupNameHistorySwap()
    }

    /**
     * Glob and regex patterns live in separate MRU histories, so when the user toggles the
     * Glob/Regexp radio we rebuild [nameCombo]'s dropdown from the matching history. The
     * currently typed text is preserved so the user doesn't lose in-progress edits when they
     * realise they picked the wrong mode.
     */
    private fun setupNameHistorySwap() {
        fun swap() {
            val current = nameText
            val regexp = regexpRadio.isSelected
            val history = TurtleCommanderSettings.getInstance().getNameSearchHistory(regexp)
            val items = linkedSetOf<String>()
            if (current.isNotEmpty()) items.add(current)
            items.addAll(history)
            if (items.isEmpty()) items.add(if (regexp) ".*" else "*")
            nameCombo.model = DefaultComboBoxModel(items.toTypedArray())
            // Restore the editor text rather than letting the new model's first item win.
            nameCombo.selectedItem = current.ifEmpty { items.first() }
        }
        globRadio.addActionListener { swap(); nameEditor.requestFocusInWindow() }
        regexpRadio.addActionListener { swap(); nameEditor.requestFocusInWindow() }
        caseSensitiveCheckBox.addActionListener { nameEditor.requestFocusInWindow() }
        resultKindAllRadio.addActionListener { nameEditor.requestFocusInWindow() }
        resultKindFilesRadio.addActionListener { nameEditor.requestFocusInWindow() }
        resultKindDirsRadio.addActionListener { nameEditor.requestFocusInWindow() }
    }

    private fun setupEnabling() {
        fun updateNameEnabled() {
            val enabled = nameCheckBox.isSelected
            nameCombo.isEnabled = enabled
            globRadio.isEnabled = enabled
            regexpRadio.isEnabled = enabled
            caseSensitiveCheckBox.isEnabled = enabled
            resultKindAllRadio.isEnabled = enabled
            resultKindFilesRadio.isEnabled = enabled
            resultKindDirsRadio.isEnabled = enabled
        }

        fun updateSizeEnabled() {
            val enabled = sizeCheckBox.isSelected
            sizeModeCombo.isEnabled = enabled
            sizeField1.isEnabled = enabled
            sizeField2.isEnabled = enabled
            sizeUnitCombo.isEnabled = enabled
        }

        fun updateCreationDateEnabled() {
            val enabled = creationDateCheckBox.isSelected
            creationDateModeCombo.isEnabled = enabled
            creationDateField1.isEnabled = enabled
            creationDateField2.isEnabled = enabled
        }

        fun updateModificationDateEnabled() {
            val enabled = modificationDateCheckBox.isSelected
            modificationDateModeCombo.isEnabled = enabled
            modificationDateField1.isEnabled = enabled
            modificationDateField2.isEnabled = enabled
        }

        fun updateContentEnabled() {
            val enabled = contentCheckBox.isSelected
            contentField.isEnabled = enabled
            contentCaseSensitiveCheckBox.isEnabled = enabled
        }

        fun updateOwnerEnabled() { ownerField.isEnabled = ownerCheckBox.isSelected }
        fun updateGroupEnabled() { groupField.isEnabled = groupCheckBox.isSelected }
        fun updatePermissionsEnabled() {
            val enabled = permissionsCheckBox.isSelected
            permissionsModeCombo.isEnabled = enabled
            permissionFlagCheckBoxes.values.forEach { it.isEnabled = enabled }
        }

        nameCheckBox.addActionListener { updateNameEnabled(); if (nameCheckBox.isSelected) nameEditor.requestFocusInWindow() }
        contentCheckBox.addActionListener { updateContentEnabled(); if (contentCheckBox.isSelected) contentEditor.requestFocusInWindow() }
        contentCaseSensitiveCheckBox.addActionListener { contentEditor.requestFocusInWindow() }
        sizeCheckBox.addActionListener { updateSizeEnabled(); if (sizeCheckBox.isSelected) sizeField1.requestFocusInWindow() }
        creationDateCheckBox.addActionListener { updateCreationDateEnabled(); if (creationDateCheckBox.isSelected) creationDateField1.requestFocusInWindow() }
        modificationDateCheckBox.addActionListener { updateModificationDateEnabled(); if (modificationDateCheckBox.isSelected) modificationDateField1.requestFocusInWindow() }
        ownerCheckBox.addActionListener { updateOwnerEnabled(); if (ownerCheckBox.isSelected) ownerField.requestFocusInWindow() }
        groupCheckBox.addActionListener { updateGroupEnabled(); if (groupCheckBox.isSelected) groupField.requestFocusInWindow() }
        permissionsCheckBox.addActionListener { updatePermissionsEnabled() }

        updateNameEnabled()
        updateContentEnabled()
        updateSizeEnabled()
        updateCreationDateEnabled()
        updateModificationDateEnabled()
        updateOwnerEnabled()
        updateGroupEnabled()
        updatePermissionsEnabled()
    }

    private fun setupSizeInBetween() {
        fun updateVisibility() {
            val inBetween = sizeModeCombo.selectedIndex == SizeFilterMode.IN_BETWEEN.ordinal
            sizeField2.isVisible = inBetween
            sizeField2Label.isVisible = inBetween
        }
        // Picking a mode is a strong signal the user wants to type a bound now, so move focus
        // to the first value field (the second only shows for "In between").
        sizeModeCombo.addActionListener { updateVisibility(); sizeField1.requestFocusInWindow() }
        // Picking a unit likewise sends focus back to the value field for immediate typing.
        sizeUnitCombo.addActionListener { sizeField1.requestFocusInWindow() }
        updateVisibility()
    }

    private fun setupDateInBetween() {
        fun updateCreation() {
            val inBetween = creationDateModeCombo.selectedIndex == DateFilterMode.IN_BETWEEN.ordinal
            creationDateField2.isVisible = inBetween
            creationDateField2Label.isVisible = inBetween
        }
        fun updateModification() {
            val inBetween = modificationDateModeCombo.selectedIndex == DateFilterMode.IN_BETWEEN.ordinal
            modificationDateField2.isVisible = inBetween
            modificationDateField2Label.isVisible = inBetween
        }
        creationDateModeCombo.addActionListener { updateCreation(); creationDateField1.requestFocusInWindow() }
        modificationDateModeCombo.addActionListener { updateModification(); modificationDateField1.requestFocusInWindow() }
        updateCreation()
        updateModification()
    }

    override fun createCenterPanel(): JComponent {
        // POSIX permissions add an Owner/Group/Others legend row plus a setuid/setgid/sticky
        // row under the rwx checkboxes, so the dialog needs more vertical room than on Windows.
        val extraHeight = if (isHostWindows) 0 else 50
        val panel = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            minimumSize = Dimension(700, 440 + extraHeight)
            preferredSize = Dimension(700, 590 + extraHeight)
        }

        // Search root
        panel.add(JBLabel("Search in:").apply { alignmentX = JComponent.LEFT_ALIGNMENT })
        panel.add(JPanel(BorderLayout()).apply {
            alignmentX = JComponent.LEFT_ALIGNMENT
            border = BorderFactory.createEmptyBorder(4, 0, 8, 0)
            add(rootField, BorderLayout.CENTER)
            maximumSize = Dimension(Int.MAX_VALUE, rootField.preferredSize.height + 8)
        })

        // Name filter
        panel.add(nameCheckBox.apply { alignmentX = JComponent.LEFT_ALIGNMENT })
        panel.add(createNamePanel())

        panel.add(Box.createVerticalStrut(8))

        // Content filter
        panel.add(contentCheckBox.apply { alignmentX = JComponent.LEFT_ALIGNMENT })
        panel.add(createContentPanel())

        panel.add(Box.createVerticalStrut(8))

        // Size filter
        panel.add(sizeCheckBox.apply { alignmentX = JComponent.LEFT_ALIGNMENT })
        panel.add(createSizePanel())

        panel.add(Box.createVerticalStrut(8))

        // Creation date filter
        panel.add(creationDateCheckBox.apply { alignmentX = JComponent.LEFT_ALIGNMENT })
        panel.add(createDatePanel(creationDateModeCombo, creationDateField1, creationDateField2, creationDateField2Label))

        panel.add(Box.createVerticalStrut(8))

        // Modification date filter
        panel.add(modificationDateCheckBox.apply { alignmentX = JComponent.LEFT_ALIGNMENT })
        panel.add(createDatePanel(modificationDateModeCombo, modificationDateField1, modificationDateField2, modificationDateField2Label))

        panel.add(Box.createVerticalStrut(8))

        // Owner & Group filters — keep the section checkbox flush with the other section
        // checkboxes (name, size, dates, permissions) by zeroing the horizontal inset on the
        // first column; the field/group checkbox/field still get padded.
        panel.add(JPanel(GridBagLayout()).apply {
            alignmentX = JComponent.LEFT_ALIGNMENT
            val gbc = GridBagConstraints().apply {
                anchor = GridBagConstraints.WEST
                insets = JBUI.insets(2, 4)
            }
            gbc.gridx = 0; gbc.gridy = 0; gbc.insets = JBUI.insets(2, 0, 2, 4)
            add(ownerCheckBox, gbc)
            gbc.insets = JBUI.insets(2, 4)
            gbc.gridx = 1; gbc.fill = GridBagConstraints.HORIZONTAL; gbc.weightx = 1.0
            if (isHostWindows) gbc.gridwidth = 3
            add(ownerField, gbc)
            if (!isHostWindows) {
                gbc.gridx = 2; gbc.fill = GridBagConstraints.NONE; gbc.weightx = 0.0
                add(groupCheckBox, gbc)
                gbc.gridx = 3; gbc.fill = GridBagConstraints.HORIZONTAL; gbc.weightx = 1.0
                add(groupField, gbc)
            }
            maximumSize = Dimension(Int.MAX_VALUE, preferredSize.height)
        })

        panel.add(Box.createVerticalStrut(8))

        // Permissions filter
        panel.add(permissionsCheckBox.apply { alignmentX = JComponent.LEFT_ALIGNMENT })
        panel.add(createPermissionsPanel())

        return panel
    }

    private fun createPermissionsPanel(): JPanel {
        return JPanel(GridBagLayout()).apply {
            alignmentX = JComponent.LEFT_ALIGNMENT
            border = BorderFactory.createEmptyBorder(2, 20, 0, 0)
            val gbc = GridBagConstraints().apply {
                anchor = GridBagConstraints.WEST
                insets = JBUI.insets(2, 4)
            }
            gbc.gridx = 0; gbc.gridy = 0
            add(permissionsModeCombo, gbc)

            // DOS: 4 flags in one row. POSIX: 9 rwx flags in one row with short r/w/x labels
            // and an Owner/Group/Others legend underneath each triplet, then a third row with
            // the setuid/setgid/sticky special bits aligned under the group they belong to.
            if (isHostWindows) {
                var col = 1
                for (flag in permissionFlagsForOs) {
                    gbc.gridx = col++
                    add(permissionFlagCheckBoxes.getValue(flag), gbc)
                }
            } else {
                val flagsPanel = JPanel(GridBagLayout())
                val fg = GridBagConstraints().apply {
                    anchor = GridBagConstraints.CENTER
                    insets = JBUI.insets(2, 4)
                }
                // Each group carries its special bit so it lands under the same column block:
                // setuid under Owner, setgid under Group, sticky under Others.
                data class PermGroup(val legend: String, val rwx: Triple<PermissionFlag, PermissionFlag, PermissionFlag>, val special: PermissionFlag)
                val groups = listOf(
                    PermGroup("Owner", Triple(PermissionFlag.OWNER_READ, PermissionFlag.OWNER_WRITE, PermissionFlag.OWNER_EXECUTE), PermissionFlag.SETUID),
                    PermGroup("Group", Triple(PermissionFlag.GROUP_READ, PermissionFlag.GROUP_WRITE, PermissionFlag.GROUP_EXECUTE), PermissionFlag.SETGID),
                    PermGroup("Others", Triple(PermissionFlag.OTHERS_READ, PermissionFlag.OTHERS_WRITE, PermissionFlag.OTHERS_EXECUTE), PermissionFlag.STICKY),
                )
                for ((groupIdx, group) in groups.withIndex()) {
                    val baseCol = groupIdx * 3
                    fg.gridy = 0
                    fg.gridwidth = 1
                    fg.fill = GridBagConstraints.NONE
                    fg.gridx = baseCol
                    flagsPanel.add(permissionFlagCheckBoxes.getValue(group.rwx.first), fg)
                    fg.gridx = baseCol + 1
                    flagsPanel.add(permissionFlagCheckBoxes.getValue(group.rwx.second), fg)
                    fg.gridx = baseCol + 2
                    flagsPanel.add(permissionFlagCheckBoxes.getValue(group.rwx.third), fg)

                    fg.gridy = 1
                    fg.gridx = baseCol
                    fg.gridwidth = 3
                    fg.fill = GridBagConstraints.HORIZONTAL
                    flagsPanel.add(JBLabel(group.legend, SwingConstants.CENTER), fg)

                    fg.gridy = 2
                    fg.gridx = baseCol
                    fg.gridwidth = 3
                    fg.fill = GridBagConstraints.NONE
                    flagsPanel.add(permissionFlagCheckBoxes.getValue(group.special), fg)
                }
                gbc.gridx = 1
                add(flagsPanel, gbc)
            }
            maximumSize = Dimension(Int.MAX_VALUE, preferredSize.height)
        }
    }

    private fun permissionLabel(flag: PermissionFlag): String = when (flag) {
        PermissionFlag.OWNER_READ, PermissionFlag.GROUP_READ, PermissionFlag.OTHERS_READ -> "r"
        PermissionFlag.OWNER_WRITE, PermissionFlag.GROUP_WRITE, PermissionFlag.OTHERS_WRITE -> "w"
        PermissionFlag.OWNER_EXECUTE, PermissionFlag.GROUP_EXECUTE, PermissionFlag.OTHERS_EXECUTE -> "x"
        PermissionFlag.SETUID -> "setuid"
        PermissionFlag.SETGID -> "setgid"
        PermissionFlag.STICKY -> "sticky"
        PermissionFlag.DOS_READ_ONLY -> "Read-only"
        PermissionFlag.DOS_HIDDEN -> "Hidden"
        PermissionFlag.DOS_SYSTEM -> "System"
        PermissionFlag.DOS_ARCHIVE -> "Archive"
    }

    private fun createNamePanel(): JPanel {
        val group = ButtonGroup()
        group.add(globRadio)
        group.add(regexpRadio)

        val resultKindGroup = ButtonGroup()
        resultKindGroup.add(resultKindAllRadio)
        resultKindGroup.add(resultKindFilesRadio)
        resultKindGroup.add(resultKindDirsRadio)
        val resultKindPanel = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.X_AXIS)
            isOpaque = false
            add(resultKindAllRadio)
            add(resultKindFilesRadio)
            add(resultKindDirsRadio)
            add(Box.createHorizontalStrut(12))
            add(JLabel("Symlinks:"))
            add(Box.createHorizontalStrut(4))
            add(symlinkFilterCombo)
        }

        return JPanel(GridBagLayout()).apply {
            alignmentX = JComponent.LEFT_ALIGNMENT
            border = BorderFactory.createEmptyBorder(2, 20, 0, 0)
            val gbc = GridBagConstraints().apply {
                anchor = GridBagConstraints.WEST
                insets = JBUI.insets(2, 4)
            }
            gbc.gridx = 0; gbc.gridy = 0; gbc.fill = GridBagConstraints.HORIZONTAL; gbc.weightx = 1.0
            gbc.gridwidth = 4
            add(nameCombo, gbc)
            gbc.gridwidth = 1; gbc.fill = GridBagConstraints.NONE; gbc.weightx = 0.0
            gbc.gridx = 0; gbc.gridy = 1
            add(globRadio, gbc)
            gbc.gridx = 1
            add(regexpRadio, gbc)
            gbc.gridx = 2
            add(caseSensitiveCheckBox, gbc)
            // Push the All/Files/Dirs radio group to the right edge of the row. fill=NONE keeps
            // the panel at its preferred width so anchor=EAST has room to push against.
            gbc.gridx = 3; gbc.fill = GridBagConstraints.NONE; gbc.weightx = 1.0
            gbc.anchor = GridBagConstraints.EAST
            add(resultKindPanel, gbc)
            maximumSize = Dimension(Int.MAX_VALUE, preferredSize.height)
        }
    }

    private fun createContentPanel(): JPanel {
        return JPanel(GridBagLayout()).apply {
            alignmentX = JComponent.LEFT_ALIGNMENT
            border = BorderFactory.createEmptyBorder(2, 20, 0, 0)
            val gbc = GridBagConstraints().apply {
                anchor = GridBagConstraints.WEST
                insets = JBUI.insets(2, 4)
            }
            gbc.gridx = 0; gbc.gridy = 0; gbc.fill = GridBagConstraints.HORIZONTAL; gbc.weightx = 1.0
            add(contentField, gbc)
            gbc.gridx = 1; gbc.fill = GridBagConstraints.NONE; gbc.weightx = 0.0
            add(contentCaseSensitiveCheckBox, gbc)
            maximumSize = Dimension(Int.MAX_VALUE, preferredSize.height)
        }
    }

    private fun createSizePanel(): JPanel {
        return JPanel(GridBagLayout()).apply {
            alignmentX = JComponent.LEFT_ALIGNMENT
            border = BorderFactory.createEmptyBorder(2, 20, 0, 0)
            val gbc = GridBagConstraints().apply {
                anchor = GridBagConstraints.WEST
                insets = JBUI.insets(2, 4)
            }
            gbc.gridx = 0; gbc.gridy = 0
            add(sizeModeCombo, gbc)
            gbc.gridx = 1
            add(sizeField1, gbc)
            gbc.gridx = 2
            add(sizeField2Label, gbc)
            gbc.gridx = 3
            add(sizeField2, gbc)
            gbc.gridx = 4
            add(sizeUnitCombo, gbc)
            maximumSize = Dimension(Int.MAX_VALUE, preferredSize.height)
        }
    }

    private fun createDatePanel(
        modeCombo: ComboBox<String>,
        field1: JBTextField,
        field2: JBTextField,
        field2Label: JBLabel,
    ): JPanel {
        return JPanel(GridBagLayout()).apply {
            alignmentX = JComponent.LEFT_ALIGNMENT
            border = BorderFactory.createEmptyBorder(2, 20, 0, 0)
            val gbc = GridBagConstraints().apply {
                anchor = GridBagConstraints.WEST
                insets = JBUI.insets(2, 4)
            }
            gbc.gridx = 0; gbc.gridy = 0
            add(modeCombo, gbc)
            gbc.gridx = 1
            add(field1, gbc)
            gbc.gridx = 2
            add(field2Label, gbc)
            gbc.gridx = 3
            add(field2, gbc)
            maximumSize = Dimension(Int.MAX_VALUE, preferredSize.height)
        }
    }

    /**
     * Validates the name pattern before the dialog closes. Called by [DialogWrapper] when the
     * user clicks Search (and continuously by [startTrackingValidation]). A non-null return keeps
     * the dialog open, highlights the returned component with a tooltip, and focuses it — so an
     * invalid glob/regex is caught immediately instead of surfacing later in the search results
     * tab, by which time the input form is already gone.
     */
    public override fun doValidate(): ValidationInfo? =
        validateRoot() ?: validateName() ?: validateSize() ?: validateDates()

    /** The search root must be a syntactically valid path — otherwise [getCriteria]'s `Path.of` throws. */
    private fun validateRoot(): ValidationInfo? {
        val text = rootField.text.trim()
        if (text.isEmpty()) return ValidationInfo("Enter a folder to search in", rootField)
        return try {
            rootPath()
            null
        } catch (e: InvalidPathException) {
            ValidationInfo("Invalid folder path: ${e.reason ?: text}", rootField)
        }
    }

    private fun belowShownRoot(text: String): List<String>? {
        val shown = shownRoot?.trimEnd('/', '\\') ?: return null
        if (text.length <= shown.length || !text.startsWith(shown)) return null
        if (text[shown.length] != '/' && text[shown.length] != '\\') return null
        return text.substring(shown.length).split('/', '\\').filter { it.isNotEmpty() }
    }

    private fun shownRootChosen(): String? {
        val text = rootField.text.trim()
        return if (shownRoot != null && (text == initialRootText || belowShownRoot(text) != null)) text else null
    }

    private fun rootPath(): Path {
        val text = rootField.text.trim()
        if (text == initialRootText) return initialRoot
        belowShownRoot(text)?.let { names -> return names.fold(initialRoot) { path, name -> path.resolve(name) } }
        if (initialRoot.fileSystem != FileSystems.getDefault()) {
            val inside = runCatching { initialRoot.fileSystem.getPath(text).takeIf { Files.exists(it) } }.getOrNull()
            if (inside != null) return inside
        }
        return Path.of(text)
    }

    private fun validateName(): ValidationInfo? {
        if (!nameCheckBox.isSelected) return null
        val pattern = nameText
        if (pattern.isBlank()) return null
        return if (regexpRadio.isSelected) {
            try {
                pattern.toRegex()
                null
            } catch (e: Exception) {
                ValidationInfo("Invalid regex: ${e.message ?: pattern}", nameEditor)
            }
        } else {
            try {
                FileSystems.getDefault().getPathMatcher("glob:$pattern")
                null
            } catch (e: Exception) {
                ValidationInfo("Invalid glob: ${e.message ?: pattern}", nameEditor)
            }
        }
    }

    /** A non-numeric size would silently become 0 ("more than 0 B" matches everything). */
    private fun validateSize(): ValidationInfo? {
        if (!sizeCheckBox.isSelected) return null
        validateSizeField(sizeField1)?.let { return it }
        if (sizeModeCombo.selectedIndex == SizeFilterMode.IN_BETWEEN.ordinal) {
            validateSizeField(sizeField2)?.let { return it }
        }
        return null
    }

    private fun validateSizeField(field: JBTextField): ValidationInfo? =
        sizeFieldError(field.text, sizeUnitCombo.selectedItem as? String)?.let { ValidationInfo(it, field) }

    /** An unparseable date would be dropped silently, running the search with no date filter. */
    private fun validateDates(): ValidationInfo? {
        validateDateField(creationDateCheckBox, creationDateModeCombo, creationDateField1, creationDateField2)?.let { return it }
        return validateDateField(modificationDateCheckBox, modificationDateModeCombo, modificationDateField1, modificationDateField2)
    }

    private fun validateDateField(
        checkBox: JCheckBox,
        modeCombo: ComboBox<String>,
        field1: JBTextField,
        field2: JBTextField,
    ): ValidationInfo? {
        if (!checkBox.isSelected) return null
        if (parseDateRange(field1.text.trim()) == null) {
            return ValidationInfo("Invalid date — use yyyy, yyyy-MM, yyyy-MM-dd, or yyyy-MM-dd HH:mm", field1)
        }
        if (modeCombo.selectedIndex == DateFilterMode.IN_BETWEEN.ordinal && parseDateRange(field2.text.trim()) == null) {
            return ValidationInfo("Invalid date — use yyyy, yyyy-MM, yyyy-MM-dd, or yyyy-MM-dd HH:mm", field2)
        }
        return null
    }

    override fun doOKAction() {
        // Only persist to the MRU history once validation has passed, so invalid patterns the
        // user fat-fingered never leak into the history dropdown. Glob and regex have separate
        // histories so the dropdown always matches the selected mode.
        val namePattern = if (nameCheckBox.isSelected && nameText.isNotBlank()) nameText else null
        if (namePattern != null) {
            TurtleCommanderSettings.getInstance()
                .addNameSearchHistory(namePattern, regexp = regexpRadio.isSelected)
        }
        val contentPattern = if (contentCheckBox.isSelected && contentText.isNotBlank()) contentText else null
        if (contentPattern != null) {
            contentField.addCurrentTextToHistory()
        }
        super.doOKAction()
    }

    fun getCriteria(): FileSearchCriteria {
        val namePattern = if (nameCheckBox.isSelected && nameText.isNotBlank()) nameText else null
        val nameMode = if (regexpRadio.isSelected) NamePatternMode.REGEXP else NamePatternMode.GLOB
        val contentPattern = if (contentCheckBox.isSelected && contentText.isNotBlank()) contentText else null

        val sizeFilter = if (sizeCheckBox.isSelected) {
            val mode = SizeFilterMode.entries[sizeModeCombo.selectedIndex]
            val unit = sizeUnitCombo.selectedItem as? String
            val size1 = SizeUnits.parseBytes(sizeField1.text, unit) ?: 0L
            val size2 = if (mode == SizeFilterMode.IN_BETWEEN) SizeUnits.parseBytes(sizeField2.text, unit) ?: 0L else null
            SizeFilter(mode, size1, size2)
        } else null

        val creationDate = parseDateFilter(creationDateCheckBox, creationDateModeCombo, creationDateField1, creationDateField2)
        val modificationDate = parseDateFilter(modificationDateCheckBox, modificationDateModeCombo, modificationDateField1, modificationDateField2)

        val owner = if (ownerCheckBox.isSelected && ownerField.text.isNotBlank()) ownerField.text.trim() else null
        val group = if (!isHostWindows && groupCheckBox.isSelected && groupField.text.isNotBlank()) groupField.text.trim() else null

        val permissions = if (permissionsCheckBox.isSelected) {
            val mode = PermissionsFilterMode.entries[permissionsModeCombo.selectedIndex]
            val selectedFlags = permissionFlagCheckBoxes.entries
                .filter { it.value.isSelected }
                .mapTo(mutableSetOf()) { it.key }
            PermissionsFilter(mode, selectedFlags)
        } else null

        return FileSearchCriteria(
            rootPath = rootPath(),
            shownRoot = shownRootChosen(),
            namePattern = namePattern,
            namePatternMode = nameMode,
            caseSensitive = caseSensitiveCheckBox.isSelected,
            resultKind = when {
                resultKindFilesRadio.isSelected -> ResultKind.FILES
                resultKindDirsRadio.isSelected -> ResultKind.DIRS
                else -> ResultKind.ALL
            },
            contentPattern = contentPattern,
            contentCaseSensitive = contentCaseSensitiveCheckBox.isSelected,
            sizeFilter = sizeFilter,
            creationDateFilter = creationDate,
            modificationDateFilter = modificationDate,
            ownerPattern = owner,
            groupPattern = group,
            permissionsFilter = permissions,
            symlinkFilter = when (symlinkFilterCombo.selectedIndex) {
                1 -> SymlinkSearchFilter.ONLY
                2 -> SymlinkSearchFilter.EXCLUDE
                else -> SymlinkSearchFilter.ANY
            },
        )
    }

    private fun parseDateFilter(
        checkBox: JCheckBox,
        modeCombo: ComboBox<String>,
        field1: JBTextField,
        field2: JBTextField,
    ): DateFilter? {
        if (!checkBox.isSelected) return null
        val mode = DateFilterMode.entries[modeCombo.selectedIndex]
        val text1 = field1.text.trim()
        val (start1, end1) = parseDateRange(text1) ?: return null
        val text2 = field2.text.trim()
        val range2 = if (mode == DateFilterMode.IN_BETWEEN) {
            parseDateRange(text2) ?: return null
        } else null
        return DateFilter(mode, start1, end1, range2?.first, range2?.second, text1, if (mode == DateFilterMode.IN_BETWEEN) text2 else null)
    }

    override fun getPreferredFocusedComponent() = nameEditor
}

internal fun sizeFieldError(text: String, unit: String?): String? {
    val trimmed = text.trim()
    if (trimmed.isEmpty()) return "Enter a size"
    if (trimmed.toBigDecimalOrNull() == null) return "Size must be a number"
    val bytes = SizeUnits.parseBytes(trimmed, unit) ?: return "Size is too large"
    if (bytes < 0) return "Size cannot be negative"
    return null
}
