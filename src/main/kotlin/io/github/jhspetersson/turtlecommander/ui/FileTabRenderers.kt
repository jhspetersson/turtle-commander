package io.github.jhspetersson.turtlecommander.ui
import java.awt.Font
import java.awt.font.TextAttribute

import com.intellij.ui.*
import com.intellij.ui.speedSearch.SpeedSearchSupply
import com.intellij.ui.speedSearch.SpeedSearchUtil
import com.intellij.ui.scale.JBUIScale
import com.intellij.util.IconUtil
import io.github.jhspetersson.turtlecommander.model.FileEntry
import io.github.jhspetersson.turtlecommander.service.ColorizationService
import io.github.jhspetersson.turtlecommander.service.ThumbnailCache
import io.github.jhspetersson.turtlecommander.settings.ColumnConfig
import io.github.jhspetersson.turtlecommander.settings.ComponentStyle
import io.github.jhspetersson.turtlecommander.settings.ResolvedStyle
import io.github.jhspetersson.turtlecommander.settings.TurtleCommanderSettings
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Component
import java.util.concurrent.ConcurrentHashMap
import javax.swing.*
import javax.swing.table.DefaultTableCellRenderer
import javax.swing.tree.DefaultMutableTreeNode

/** Resolves the color-rule engine's effective style for [entry], respecting the tab-level master switch. */
internal fun resolvedStyleFor(entry: FileEntry, enableHighlighting: Boolean): ResolvedStyle =
    if (enableHighlighting) ColorizationService.getInstance().resolve(entry) else ResolvedStyle.EMPTY

internal fun ResolvedStyle.fontJBColor(): Color? = parseHexColor(fontColor)
internal fun ResolvedStyle.backgroundJBColor(): Color? = parseHexColor(backgroundColor)
internal fun ResolvedStyle.iconDotJBColor(): Color? = parseHexColor(iconDotColor)

/**
 * Builds the colored-text attributes for a filename cell, OR-ing in strikeout when the rule
 * requests it. [baseStyle] is a [SimpleTextAttributes] style bitmask (the `Font.PLAIN/BOLD/ITALIC`
 * bits line up with `STYLE_PLAIN/BOLD/ITALIC`).
 */
internal fun nameTextAttributes(baseStyle: Int, fg: Color?, strikethrough: Boolean?): SimpleTextAttributes {
    val bits = if (strikethrough == true) baseStyle or SimpleTextAttributes.STYLE_STRIKEOUT else baseStyle
    return SimpleTextAttributes(bits, fg)
}

private val STRIKE_FONT_ATTRS = mapOf(TextAttribute.STRIKETHROUGH to TextAttribute.STRIKETHROUGH_ON)

/** [base] with a strikethrough applied for label-based renderers (thumbnail names). */
private val struckFonts = ConcurrentHashMap<Font, Font>()

internal fun strikeFont(base: Font, strikethrough: Boolean): Font =
    if (strikethrough) struckFonts.computeIfAbsent(base) { it.deriveFont(STRIKE_FONT_ATTRS) } else base

private data class RuleFontKey(val base: Font, val style: Int?, val size: Int?)

private val ruleFonts = ConcurrentHashMap<RuleFontKey, Font>()

internal fun ruleFont(base: Font, style: Int?, size: Int?): Font {
    if (style == null && size == null) return base
    if (ruleFonts.size > 256) ruleFonts.clear()
    return ruleFonts.computeIfAbsent(RuleFontKey(base, style, size)) {
        base.deriveFont(style ?: base.style, (size ?: base.size).toFloat())
    }
}

private val INVALID_COLOR = Any()
private val parsedHexColors = ConcurrentHashMap<String, Any>()

private fun parseHexColor(hex: String): Color? {
    if (hex.isBlank()) return null
    return parsedHexColors.computeIfAbsent(hex) {
        try { Color.decode(it) } catch (_: Exception) { INVALID_COLOR }
    } as? Color
}

/**
 * Wraps matched speed-search substrings in an HTML <span> so they appear highlighted
 * in JLabel-based renderers (which don't support SimpleColoredComponent's native path).
 * Returns the original text unchanged when no speed search is active or no match exists.
 */
internal fun highlightSpeedSearchMatches(speedSearchComponent: JComponent, text: String): String {
    val supply = SpeedSearchSupply.getSupply(speedSearchComponent) ?: return text
    val fragments = supply.matchingFragments(text) ?: return text
    val ordered = fragments.sortedBy { it.startOffset }
    if (ordered.isEmpty()) return text
    val bg = UIManager.getColor("SearchMatch.startBackground")
        ?: UIManager.getColor("SpeedSearch.background")
        ?: JBColor(Color(0xFFC800), Color(0x5E5339))
    val fg = UIManager.getColor("SearchMatch.foreground")
        ?: UIManager.getColor("SpeedSearch.foreground")
    val style = buildString {
        append("background:").append(toHex(bg)).append(';')
        if (fg != null) append("color:").append(toHex(fg)).append(';')
    }
    val sb = StringBuilder("<html>")
    var cursor = 0
    for (range in ordered) {
        val start = range.startOffset.coerceIn(0, text.length)
        val end = range.endOffset.coerceIn(start, text.length)
        if (start > cursor) sb.append(escapeHtml(text.substring(cursor, start)))
        sb.append("<span style='").append(style).append("'>")
        sb.append(escapeHtml(text.substring(start, end)))
        sb.append("</span>")
        cursor = end
    }
    if (cursor < text.length) sb.append(escapeHtml(text.substring(cursor)))
    sb.append("</html>")
    return sb.toString()
}

private fun toHex(c: Color): String = "#%02X%02X%02X".format(c.red, c.green, c.blue)

private fun escapeHtml(s: String): String = buildString(s.length) {
    for (c in s) when (c) {
        '<' -> append("&lt;")
        '>' -> append("&gt;")
        '&' -> append("&amp;")
        else -> append(c)
    }
}

private val DEFAULT_COLUMN_WIDTHS = mapOf(
    "Name" to 275,
    "Ext" to 80,
    "Size" to 100,
    "Date Created" to 150,
    "Date Modified" to 150,
    "User" to 100,
    "Group" to 100,
    "Permissions" to 100,
    "Inode" to 120,
    "Links" to 70,
)

internal fun applyDefaultColumnWidths(tab: FileTab) {
    val cm = tab.table.columnModel
    for (i in 0 until cm.columnCount) {
        val tc = cm.getColumn(i)
        val name = COLUMN_NAME_TO_MODEL_INDEX.entries.find { it.value == tc.modelIndex }?.key
        val width = DEFAULT_COLUMN_WIDTHS[name] ?: 80
        tc.preferredWidth = width
        tc.width = width
    }
}

internal val COLUMN_NAME_TO_MODEL_INDEX = mapOf(
    "Name" to FileTableModel.COL_NAME,
    "Ext" to FileTableModel.COL_EXT,
    "Size" to FileTableModel.COL_SIZE,
    "Date Created" to FileTableModel.COL_CREATED,
    "Date Modified" to FileTableModel.COL_DATE,
    "User" to FileTableModel.COL_OWNER,
    "Group" to FileTableModel.COL_GROUP,
    "Permissions" to FileTableModel.COL_PERMS,
    "Inode" to FileTableModel.COL_INODE,
    "Links" to FileTableModel.COL_LINKS,
)

internal fun applyColumnConfig(tab: FileTab) {
    val table = tab.table
    val columns = TurtleCommanderSettings.getInstance().getEffectiveColumns()
    val columnStyleMap = mutableMapOf<Int, ComponentStyle>()

    for (col in columns) {
        if (!col.style.isDefault()) {
            val modelIdx = COLUMN_NAME_TO_MODEL_INDEX[col.id] ?: continue
            columnStyleMap[modelIdx] = col.style
        }
    }

    // Set renderers on all columns first (before removing any)
    for (i in 0 until table.columnModel.columnCount) {
        val tc = table.columnModel.getColumn(i)
        val modelIdx = tc.modelIndex
        val style = columnStyleMap[modelIdx]
        if (modelIdx == FileTableModel.COL_NAME) {
            tc.cellRenderer = StyledFileNameCellRenderer(tab, style)
        } else {
            tc.cellRenderer = StyledDisplayValueRenderer(tab, style)
        }
    }
    applyDefaultColumnWidths(tab)
    applyColumnLayout(table, columns)
}

internal fun applyColumnLayout(table: JTable, columns: List<ColumnConfig>) {
    val desiredOrder = columns.filter { it.visible }.mapNotNull { COLUMN_NAME_TO_MODEL_INDEX[it.id] }
    val columnModel = table.columnModel
    for (i in columnModel.columnCount - 1 downTo 0) {
        val tc = columnModel.getColumn(i)
        if (tc.modelIndex !in desiredOrder) table.removeColumn(tc)
    }
    for ((targetViewIdx, wantedModelIdx) in desiredOrder.withIndex()) {
        val currentViewIdx = (0 until columnModel.columnCount)
            .firstOrNull { columnModel.getColumn(it).modelIndex == wantedModelIdx } ?: continue
        if (currentViewIdx != targetViewIdx && targetViewIdx < columnModel.columnCount) {
            columnModel.moveColumn(currentViewIdx, targetViewIdx)
        }
    }
}

internal class StyledFileNameCellRenderer(
    private val tab: FileTab,
    private val style: ComponentStyle?,
) : ColoredTableCellRenderer() {
    init {
        // Let us paint our own background (including inactive-selection tint).
        isOpaque = true
    }

    override fun customizeCellRenderer(
        table: JTable,
        value: Any?,
        selected: Boolean,
        hasFocus: Boolean,
        row: Int,
        column: Int,
    ) {
        val modelRow = table.convertRowIndexToModel(row)
        val entry = tab.tableModel.getEntryAt(modelRow)
        val isMarked = entry != null && entry.path in tab.markedPaths
        val isCursor = row == table.selectionModel.leadSelectionIndex
        val resolved = if (entry != null) resolvedStyleFor(entry, tab.enableFileNameHighlighting) else ResolvedStyle.EMPTY
        icon = if (entry != null) fileEntryIcon(entry, tab.enableFileNameHighlighting, resolved) else null
        toolTipText = when {
            entry?.isSymbolicLink == true && entry.linkTarget != null ->
                "→ ${entry.linkTarget}" + if (entry.isBrokenSymlink) " (broken)" else ""
            entry?.isNamedPipe == true -> "Named pipe (FIFO)"
            else -> null
        }

        if (isMarked && isCursor) {
            background = MARK_CURSOR_BACKGROUND
        } else if (isMarked) {
            background = MARK_BACKGROUND
        } else if (isCursor) {
            background = if (table.hasFocus()) table.selectionBackground else tab.inactiveSelectionBackground()
        } else if (selected && !table.hasFocus()) {
            background = tab.inactiveSelectionBackground()
        } else if (!selected) {
            background = resolved.backgroundJBColor() ?: table.background
        }

        val fg: Color? = when {
            isMarked && isCursor -> table.foreground
            isMarked -> table.foreground
            isCursor && table.hasFocus() -> table.selectionForeground
            isCursor -> tab.inactiveSelectionForeground()
            selected && !table.hasFocus() -> tab.inactiveSelectionForeground()
            selected -> null // default selection foreground from ColoredTableCellRenderer
            else -> resolved.fontJBColor() ?: style?.parsedFontColor() ?: table.foreground
        }

        val columnFont = style?.getFont(table.font) ?: table.font
        val attrs = nameTextAttributes(resolved.fontStyle ?: columnFont.style, fg, resolved.strikethrough)
        val text = value as? String ?: value?.toString().orEmpty()
        append(text, attrs)
        font = ruleFont(columnFont, null, resolved.fontSize)

        SpeedSearchUtil.applySpeedSearchHighlighting(table, this, true, selected)

        // Suppress the focus rectangle the LAF paints around the focused cell.
        // ColoredTableCellRenderer may install a focus border in super; clear it.
        border = null
    }
}

internal class StyledDisplayValueRenderer(
    private val tab: FileTab,
    private val style: ComponentStyle?,
) : DefaultTableCellRenderer() {
    override fun getTableCellRendererComponent(
        table: JTable,
        value: Any?,
        isSelected: Boolean,
        hasFocus: Boolean,
        row: Int,
        column: Int,
    ): Component {
        val modelRow = table.convertRowIndexToModel(row)
        val modelCol = table.convertColumnIndexToModel(column)
        val displayValue = tab.tableModel.getDisplayValue(modelRow, modelCol)
        val entry = tab.tableModel.getEntryAt(modelRow)
        val isMarked = entry != null && entry.path in tab.markedPaths
        val isCursor = row == table.selectionModel.leadSelectionIndex
        val comp = super.getTableCellRendererComponent(table, displayValue, isSelected, false, row, column)
        if (isMarked && isCursor) {
            background = MARK_CURSOR_BACKGROUND
            foreground = table.foreground
        } else if (isMarked) {
            background = MARK_BACKGROUND
            foreground = table.foreground
        } else if (isCursor) {
            background = if (table.hasFocus()) table.selectionBackground else tab.inactiveSelectionBackground()
            foreground = if (table.hasFocus()) table.selectionForeground else tab.inactiveSelectionForeground()
        } else if (isSelected && !table.hasFocus()) {
            background = tab.inactiveSelectionBackground()
            foreground = tab.inactiveSelectionForeground()
        } else if (!isSelected) {
            background = table.background
            foreground = style?.parsedFontColor() ?: table.foreground
        }
        if (style != null) {
            val f = style.getFont(table.font)
            if (f != null) font = f
        }
        return comp
    }
}

private object InactiveSelectionColor {
    var custom: String? = null
    var active: Color? = null
    var background: Color? = null
    var color: Color? = null
}

internal fun FileTab.inactiveSelectionBackground(): Color {
    val custom = TurtleCommanderSettings.getInstance().state.styles.panelStyle.selectedColor
    val active = table.selectionBackground
    val bg = table.background
    val memo = InactiveSelectionColor
    memo.color?.let { cached ->
        if (memo.custom == custom && memo.active == active && memo.background == bg) return cached
    }
    fun blend(a: Int, b: Int) = (a + b) / 2
    val blended = Color(blend(active.red, bg.red), blend(active.green, bg.green), blend(active.blue, bg.blue))
    val color = parseHexColor(custom) ?: JBColor(blended, blended)
    memo.custom = custom
    memo.active = active
    memo.background = bg
    memo.color = color
    return color
}

internal fun FileTab.inactiveSelectionForeground(): Color {
    return table.foreground
}

// Persistent marks (Insert/Space) get their own warm-amber background so they remain
// visually distinct from the cursor row's active selection. Default theme blue is reserved
// for the cursor-only row; the cursor-on-marked combo uses a deeper, saturated orange.
internal val MARK_BACKGROUND: JBColor = JBColor(Color(0xFFD180), Color(0x6B4A1F))
internal val MARK_CURSOR_BACKGROUND: JBColor = JBColor(Color(0xFF8C42), Color(0xA86A20))

internal class FileListCellRenderer(private val tab: FileTab) : ColoredListCellRenderer<FileEntry>() {
    override fun customizeCellRenderer(
        list: JList<out FileEntry>,
        value: FileEntry?,
        index: Int,
        selected: Boolean,
        hasFocus: Boolean,
    ) {
        val entry = value ?: return
        val isMarked = entry.path in tab.markedPaths
        val isCursor = index == list.selectionModel.leadSelectionIndex
        val resolved = resolvedStyleFor(entry, tab.enableFileNameHighlighting)
        icon = fileEntryIcon(entry, tab.enableFileNameHighlighting, resolved)
        if (isMarked && isCursor) {
            background = MARK_CURSOR_BACKGROUND
        } else if (isMarked) {
            background = MARK_BACKGROUND
        } else if (isCursor) {
            background = list.selectionBackground
        } else if (!selected) {
            resolved.backgroundJBColor()?.let { background = it }
        }
        val fg: Color? = when {
            isMarked && isCursor -> list.foreground
            isMarked -> list.foreground
            isCursor -> list.selectionForeground
            selected -> null
            else -> resolved.fontJBColor()
        }
        val attrs = nameTextAttributes(resolved.fontStyle ?: SimpleTextAttributes.STYLE_PLAIN, fg, resolved.strikethrough)
        append(entry.name, attrs)
        font = ruleFont(list.font, null, resolved.fontSize)
        SpeedSearchUtil.applySpeedSearchHighlighting(list, this, true, selected)
    }
}

internal class FileThumbnailCellRenderer(private val tab: FileTab) : ListCellRenderer<FileEntry> {
    private val panel = JPanel(BorderLayout())
    private val iconLabel = JLabel()
    private val nameLabel = JLabel()
    private val scaledIcons = HashMap<Icon, Icon>()
    private var scaledIconsSysScale = 0f

    init {
        panel.isOpaque = true
        panel.border = BorderFactory.createEmptyBorder(6, 4, 4, 4)
        iconLabel.horizontalAlignment = JLabel.CENTER
        iconLabel.verticalAlignment = JLabel.CENTER
        nameLabel.horizontalAlignment = JLabel.CENTER
        panel.add(iconLabel, BorderLayout.CENTER)
        panel.add(nameLabel, BorderLayout.SOUTH)
    }

    override fun getListCellRendererComponent(
        list: JList<out FileEntry>,
        value: FileEntry?,
        index: Int,
        isSelected: Boolean,
        cellHasFocus: Boolean,
    ): Component {
        val entry = value ?: return panel
        val thumbnail = if (!entry.isDirectory && !entry.isParentLink && ThumbnailCache.isImageFile(entry.name)) {
            val thumbnailCache = ThumbnailCache.getInstance()
            val cached = thumbnailCache.getCachedThumbnail(entry.path)
            if (cached == null || !thumbnailCache.isCurrent(entry.path, entry.lastModified)) {
                thumbnailCache.requestThumbnail(
                    entry.path, entry.lastModified,
                    isStillVisible = {
                        index in tab.thumbnailList.firstVisibleIndex..tab.thumbnailList.lastVisibleIndex
                    },
                ) {
                    tab.thumbnailList.repaint()
                }
            }
            cached
        } else null

        val resolved = resolvedStyleFor(entry, tab.enableFileNameHighlighting)
        if (thumbnail != null) {
            iconLabel.icon = thumbnail
        } else {
            val entryIcon = fileEntryIcon(entry, tab.enableFileNameHighlighting, resolved)
            iconLabel.icon = scaledIcon(entryIcon, list)
        }
        val name = entry.name
        val displayName = if (name.length > 16) name.substring(0, 14) + "\u2026" else name
        nameLabel.text = highlightSpeedSearchMatches(list, displayName)
        nameLabel.toolTipText = name
        nameLabel.font = strikeFont(ruleFont(list.font, resolved.fontStyle, resolved.fontSize), resolved.strikethrough == true)
        val isMarked = entry.path in tab.markedPaths
        val isCursor = index == list.selectionModel.leadSelectionIndex
        if (isMarked && isCursor) {
            panel.background = MARK_CURSOR_BACKGROUND
            nameLabel.foreground = list.foreground
        } else if (isMarked) {
            panel.background = MARK_BACKGROUND
            nameLabel.foreground = list.foreground
        } else if (isCursor) {
            panel.background = list.selectionBackground
            nameLabel.foreground = list.selectionForeground
        } else if (isSelected) {
            panel.background = list.selectionBackground
            nameLabel.foreground = list.selectionForeground
        } else {
            panel.background = resolved.backgroundJBColor() ?: list.background
            nameLabel.foreground = resolved.fontJBColor() ?: list.foreground
        }
        return panel
    }

    private fun scaledIcon(icon: Icon, list: JList<*>): Icon {
        val sysScale = JBUIScale.sysScale(list)
        if (sysScale != scaledIconsSysScale) {
            scaledIcons.clear()
            scaledIconsSysScale = sysScale
        }
        return scaledIcons.getOrPut(icon) { IconUtil.scale(icon, list, 2.0f) }
    }
}

internal class FileTreeCellRenderer(private val tab: FileTab) : ColoredTreeCellRenderer() {
    override fun customizeCellRenderer(
        tree: JTree,
        value: Any?,
        selected: Boolean,
        expanded: Boolean,
        leaf: Boolean,
        row: Int,
        hasFocus: Boolean,
    ) {
        val node = value as? DefaultMutableTreeNode ?: return
        val entry = node.userObject as? FileEntry ?: run {
            append(node.userObject?.toString().orEmpty())
            return
        }
        val isMarked = entry.path in tab.markedPaths
        val isCursor = row == tree.leadSelectionRow
        val resolved = resolvedStyleFor(entry, tab.enableFileNameHighlighting)
        icon = fileEntryIcon(entry, tab.enableFileNameHighlighting, resolved)
        if (isMarked && isCursor) {
            background = MARK_CURSOR_BACKGROUND
        } else if (isMarked) {
            background = MARK_BACKGROUND
        } else if (isCursor) {
            background = UIManager.getColor("Tree.selectionBackground") ?: tree.background
        } else if (!selected) {
            resolved.backgroundJBColor()?.let { background = it }
        }
        val fg: Color? = when {
            isMarked && isCursor -> tree.foreground
            isMarked -> tree.foreground
            isCursor -> UIManager.getColor("Tree.selectionForeground") ?: tree.foreground
            selected -> null
            else -> resolved.fontJBColor()
        }
        val attrs = nameTextAttributes(resolved.fontStyle ?: SimpleTextAttributes.STYLE_PLAIN, fg, resolved.strikethrough)
        append(entry.name, attrs)
        font = ruleFont(tree.font, null, resolved.fontSize)
        SpeedSearchUtil.applySpeedSearchHighlighting(tree, this, true, selected)
    }
}
