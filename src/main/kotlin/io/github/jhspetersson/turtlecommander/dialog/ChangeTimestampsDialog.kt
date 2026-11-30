package io.github.jhspetersson.turtlecommander.dialog

import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.ValidationInfo
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBTextField
import com.intellij.util.ui.FormBuilder
import com.intellij.util.ui.JBUI
import io.github.jhspetersson.turtlecommander.model.FileEntry
import io.github.jhspetersson.turtlecommander.operation.FileTimestamps
import io.github.jhspetersson.turtlecommander.operation.FileTimestampsOperation
import io.github.jhspetersson.turtlecommander.operation.TimestampRequest
import io.github.jhspetersson.turtlecommander.ui.installStandardContextMenu
import java.awt.BorderLayout
import java.nio.file.attribute.FileTime
import java.time.Instant
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JPanel

internal class ChangeTimestampsDialog(
    project: Project?,
    private val entries: List<FileEntry>,
    current: FileTimestamps?,
    creationEditable: Boolean,
    accessEditable: Boolean,
    private val clock: () -> Instant = Instant::now,
) : DialogWrapper(project) {

    internal inner class Row(label: String, initial: FileTime?, editable: Boolean) {
        val check = JBCheckBox(label)
        val field = JBTextField(FileTimestampsOperation.format(initial ?: FileTime.from(clock())), 19)
        val nowButton = JButton("Now")

        init {
            check.isEnabled = editable
            if (!editable) check.toolTipText = "Cannot be changed here"
            field.installStandardContextMenu()
            sync()
            check.addItemListener { sync() }
            nowButton.addActionListener {
                field.text = FileTimestampsOperation.format(FileTime.from(clock()))
                check.isSelected = true
            }
        }

        private fun sync() {
            field.isEnabled = check.isSelected
            nowButton.isEnabled = check.isEnabled
        }

        fun panel(): JComponent = JPanel(BorderLayout(JBUI.scale(6), 0)).apply {
            add(field, BorderLayout.CENTER)
            add(nowButton, BorderLayout.EAST)
        }

        fun value(): FileTime? = if (check.isSelected) FileTimestampsOperation.parse(field.text) else null
    }

    internal val modifiedRow = Row("Modified:", current?.modified, true)
    internal val createdRow = Row("Created:", current?.created, creationEditable)
    internal val accessedRow = Row("Accessed:", current?.accessed, accessEditable)
    internal val includeContents = JBCheckBox("Also change the contents of directories")

    var result: TimestampRequest? = null
        private set

    init {
        title = "Change Timestamps"
        setOKButtonText("Change")
        includeContents.isVisible = entries.any { it.isDirectory }
        init()
    }

    override fun createCenterPanel(): JComponent {
        val subject = if (entries.size == 1) "\"${entries[0].name}\"" else "${entries.size} items"
        return FormBuilder.createFormBuilder()
            .addComponent(JBLabel("Change timestamps of $subject:"))
            .addVerticalGap(JBUI.scale(8))
            .addLabeledComponent(createdRow.check, createdRow.panel())
            .addLabeledComponent(modifiedRow.check, modifiedRow.panel())
            .addLabeledComponent(accessedRow.check, accessedRow.panel())
            .addVerticalGap(JBUI.scale(8))
            .addComponent(includeContents)
            .addComponent(JBLabel("Format: ${FileTimestampsOperation.PATTERN}, local time").apply {
                foreground = JBUI.CurrentTheme.ContextHelp.FOREGROUND
            })
            .panel
    }

    override fun getPreferredFocusedComponent(): JComponent = modifiedRow.check

    public override fun doValidate(): ValidationInfo? {
        val rows = listOf(createdRow, modifiedRow, accessedRow)
        if (rows.none { it.check.isSelected }) return ValidationInfo("Choose at least one timestamp to change", modifiedRow.check)
        val invalid = rows.firstOrNull { it.check.isSelected && it.value() == null } ?: return null
        return ValidationInfo("Use the format ${FileTimestampsOperation.PATTERN}", invalid.field)
    }

    internal fun request(): TimestampRequest = TimestampRequest(
        FileTimestamps(createdRow.value(), modifiedRow.value(), accessedRow.value()),
        includeContents.isVisible && includeContents.isSelected,
    )

    override fun doOKAction() {
        result = request()
        super.doOKAction()
    }
}
