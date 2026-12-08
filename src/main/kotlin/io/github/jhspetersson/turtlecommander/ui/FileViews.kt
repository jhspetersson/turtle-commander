package io.github.jhspetersson.turtlecommander.ui

import java.awt.Rectangle
import javax.swing.JComponent
import javax.swing.JList
import javax.swing.JTable
import javax.swing.JTree

internal interface FileView {
    val component: JComponent
    val card: String
    val rowCount: Int
    val selectedRow: Int
    fun selectRow(row: Int)
    fun rowBounds(row: Int): Rectangle?
}

internal class TableFileView(private val table: JTable) : FileView {
    override val component: JComponent get() = table
    override val card: String get() = FileTab.VIEW_TABLE
    override val rowCount: Int get() = table.rowCount
    override val selectedRow: Int
        get() = table.selectionModel.leadSelectionIndex.takeIf { it in 0 until table.rowCount } ?: table.selectedRow

    override fun selectRow(row: Int) {
        table.setRowSelectionInterval(row, row)
        table.scrollRectToVisible(table.getCellRect(row, 0, true))
    }

    override fun rowBounds(row: Int): Rectangle? = table.getCellRect(row, 0, true)
}

internal class ListFileView(private val list: JList<*>, override val card: String) : FileView {
    override val component: JComponent get() = list
    override val rowCount: Int get() = list.model.size
    override val selectedRow: Int
        get() = list.leadSelectionIndex.takeIf { it in 0 until list.model.size } ?: list.selectedIndex

    override fun selectRow(row: Int) {
        list.selectedIndex = row
        list.ensureIndexIsVisible(row)
    }

    override fun rowBounds(row: Int): Rectangle? = list.getCellBounds(row, row)
}

internal class TreeFileView(private val tree: JTree) : FileView {
    override val component: JComponent get() = tree
    override val card: String get() = FileTab.VIEW_TREE
    override val rowCount: Int get() = tree.rowCount
    override val selectedRow: Int get() = tree.leadSelectionRow

    override fun selectRow(row: Int) {
        tree.setSelectionRow(row)
        tree.scrollRowToVisible(row)
    }

    override fun rowBounds(row: Int): Rectangle? = tree.getRowBounds(row)
}
