package io.github.jhspetersson.turtlecommander.ui

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.EditorKind
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.editor.highlighter.EditorHighlighterFactory
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.project.Project
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import io.github.jhspetersson.turtlecommander.model.FileEntry
import io.github.jhspetersson.turtlecommander.service.FileOperationService
import io.github.jhspetersson.turtlecommander.util.DateTimeFormatters
import io.github.jhspetersson.turtlecommander.util.formatSize
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.awt.BorderLayout
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import javax.swing.BoxLayout
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.SwingConstants

internal class QuickViewPanel(
    private val project: Project,
    onClose: () -> Unit,
) : JPanel(BorderLayout()), Disposable {

    private val fileOps = project.service<FileOperationService>()
    private val nameLabel = JBLabel(" ")
    private val detailsLabel = JBLabel(" ")
    private val body = JPanel(BorderLayout())
    private var editor: Editor? = null
    private var shownKey: Any? = NOTHING_SHOWN_YET
    private var loading: Job? = null
    private var generation = 0
    private var disposed = false

    internal var loader: (FileEntry) -> QuickViewContent = ::loadQuickViewContent
    internal var debounceMillis = 120L
    internal var shownEntry: FileEntry? = null
        private set
    internal var shownContent: QuickViewContent? = null
        private set
    internal val detailsText: String get() = detailsLabel.text

    init {
        nameLabel.font = nameLabel.font.deriveFont(java.awt.Font.BOLD)
        detailsLabel.foreground = UIUtil.getContextHelpForeground()
        val titles = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            isOpaque = false
            add(nameLabel)
            add(detailsLabel)
        }
        val header = JPanel(BorderLayout(8, 0)).apply {
            border = JBUI.Borders.empty(6, 8)
            add(titles, BorderLayout.CENTER)
            add(JPanel(BorderLayout()).apply {
                isOpaque = false
                add(TabCloseButton(onClose), BorderLayout.NORTH)
            }, BorderLayout.EAST)
        }
        add(header, BorderLayout.NORTH)
        add(body, BorderLayout.CENTER)
    }

    fun show(entry: FileEntry?) {
        val key = entry?.let { Triple(it.path, it.size, it.lastModified) }
        if (key == shownKey) return
        shownKey = key
        val mine = ++generation
        loading?.cancel()
        if (entry == null) {
            present(null, QuickViewContent.Message("Nothing to preview"))
            return
        }
        nameLabel.text = entry.name
        detailsLabel.text = details(entry, null)
        loading = fileOps.launch {
            delay(debounceMillis)
            val content = withContext(Dispatchers.IO) { loader(entry) }
            withContext(Dispatchers.EDT) {
                if (mine == generation && !disposed) present(entry, content)
            }
        }
    }

    private fun present(entry: FileEntry?, content: QuickViewContent) {
        releaseEditor()
        body.removeAll()
        shownEntry = entry
        shownContent = content
        nameLabel.text = entry?.name ?: " "
        detailsLabel.text = entry?.let { details(it, content) } ?: " "
        body.add(
            when (content) {
                is QuickViewContent.Text -> textViewer(entry?.name.orEmpty(), content.text)
                is QuickViewContent.Picture -> PictureView(content.image)
                is QuickViewContent.Folder -> message(folderSummary(content))
                is QuickViewContent.Message -> message(content.text)
            },
            BorderLayout.CENTER,
        )
        body.revalidate()
        body.repaint()
    }

    private fun details(entry: FileEntry, content: QuickViewContent?): String {
        val parts = mutableListOf<String>()
        parts += if (entry.isDirectory) "Folder" else formatSize(entry.size)
        entry.lastModified?.let { parts += DateTimeFormatters.format(it.toMillis()) }
        when (content) {
            is QuickViewContent.Picture -> parts += "${content.width} × ${content.height}"
            is QuickViewContent.Text -> if (content.truncated) parts += "first ${formatSize(QUICK_VIEW_TEXT_LIMIT.toLong())} shown"
            else -> {}
        }
        return parts.joinToString("  ·  ")
    }

    private fun folderSummary(folder: QuickViewContent.Folder): String {
        val more = if (folder.complete) "" else " or more"
        return "${folder.folders} folder(s), ${folder.files} file(s)$more"
    }

    private fun message(text: String): JComponent =
        JBLabel(text, SwingConstants.CENTER).apply { foreground = UIUtil.getContextHelpForeground() }

    private fun textViewer(name: String, text: String): JComponent {
        val factory = EditorFactory.getInstance()
        val viewer = factory.createViewer(factory.createDocument(text), project, EditorKind.PREVIEW)
        editor = viewer
        (viewer as? EditorEx)?.highlighter = EditorHighlighterFactory.getInstance()
            .createEditorHighlighter(project, FileTypeManager.getInstance().getFileTypeByFileName(name))
        viewer.settings.apply {
            isLineMarkerAreaShown = false
            isFoldingOutlineShown = false
            isIndentGuidesShown = false
            isRightMarginShown = false
            isCaretRowShown = false
            additionalLinesCount = 0
            additionalColumnsCount = 0
        }
        return viewer.component
    }

    private fun releaseEditor() {
        editor?.let { EditorFactory.getInstance().releaseEditor(it) }
        editor = null
    }

    override fun dispose() {
        disposed = true
        loading?.cancel()
        releaseEditor()
    }

    private class PictureView(private val image: BufferedImage) : JComponent() {
        override fun paintComponent(g: Graphics) {
            if (image.width <= 0 || image.height <= 0 || width <= 0 || height <= 0) return
            val scale = minOf(1.0, width.toDouble() / image.width, height.toDouble() / image.height)
            val shownWidth = (image.width * scale).toInt().coerceAtLeast(1)
            val shownHeight = (image.height * scale).toInt().coerceAtLeast(1)
            val g2 = g.create() as Graphics2D
            try {
                g2.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
                g2.drawImage(image, (width - shownWidth) / 2, (height - shownHeight) / 2, shownWidth, shownHeight, null)
            } finally {
                g2.dispose()
            }
        }
    }

    private companion object {
        val NOTHING_SHOWN_YET = Any()
    }
}
