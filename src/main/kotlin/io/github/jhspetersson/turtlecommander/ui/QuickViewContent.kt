package io.github.jhspetersson.turtlecommander.ui

import com.intellij.openapi.util.text.StringUtil
import io.github.jhspetersson.turtlecommander.model.FileEntry
import io.github.jhspetersson.turtlecommander.util.decodeText
import io.github.jhspetersson.turtlecommander.util.fileErrorMessage
import io.github.jhspetersson.turtlecommander.util.isBinaryFileName
import io.github.jhspetersson.turtlecommander.util.isPipeOrDevice
import io.github.jhspetersson.turtlecommander.vfs.OpenVfsRegistry
import java.awt.image.BufferedImage
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO

internal sealed interface QuickViewContent {
    data class Text(val text: String, val truncated: Boolean) : QuickViewContent
    class Picture(val image: BufferedImage, val width: Int, val height: Int) : QuickViewContent
    data class Folder(val folders: Int, val files: Int, val complete: Boolean) : QuickViewContent
    data class Message(val text: String) : QuickViewContent
}

internal const val QUICK_VIEW_TEXT_LIMIT = 1024 * 1024
internal const val QUICK_VIEW_FOLDER_LIMIT = 10_000
internal const val QUICK_VIEW_PICTURE_SIDE = 2048
internal const val QUICK_VIEW_BINARY = "Binary file"

internal fun loadQuickViewContent(entry: FileEntry): QuickViewContent = try {
    when {
        entry.isDirectory -> countFolder(entry.path)
        entry.isNamedPipe || isPipeOrDevice(entry.path) -> QuickViewContent.Message("Named pipe or device")
        else -> readFile(entry)
    }
} catch (e: Exception) {
    QuickViewContent.Message("Cannot read ${entry.name}: ${fileErrorMessage(e)}")
}

private fun countFolder(path: Path): QuickViewContent.Folder {
    var folders = 0
    var files = 0
    Files.newDirectoryStream(path).use { children ->
        for (child in children) {
            if (folders + files >= QUICK_VIEW_FOLDER_LIMIT) return QuickViewContent.Folder(folders, files, false)
            if (Files.isDirectory(child)) folders++ else files++
        }
    }
    return QuickViewContent.Folder(folders, files, true)
}

private fun readFile(entry: FileEntry): QuickViewContent {
    OpenVfsRegistry.materializeIfNeeded(entry.path)
    if (hasPictureSuffix(entry.name)) readPicture(entry.path)?.let { return it }
    if (isBinaryFileName(entry.name)) return QuickViewContent.Message(QUICK_VIEW_BINARY)
    val bytes = Files.newInputStream(entry.path).use { it.readNBytes(QUICK_VIEW_TEXT_LIMIT + 1) }
    val truncated = bytes.size > QUICK_VIEW_TEXT_LIMIT
    val shown = if (truncated) bytes.copyOf(QUICK_VIEW_TEXT_LIMIT) else bytes
    val text = decodeText(shown, complete = !truncated) ?: return QuickViewContent.Message(QUICK_VIEW_BINARY)
    return QuickViewContent.Text(StringUtil.convertLineSeparators(text), truncated)
}

private fun hasPictureSuffix(name: String): Boolean {
    val suffix = name.substringAfterLast('.', "")
    return suffix.isNotEmpty() && ImageIO.getReaderFileSuffixes().any { it.equals(suffix, ignoreCase = true) }
}

private fun readPicture(path: Path): QuickViewContent.Picture? = runCatching {
    Files.newInputStream(path).use { raw ->
        ImageIO.createImageInputStream(raw)?.use { stream ->
            val readers = ImageIO.getImageReaders(stream)
            if (!readers.hasNext()) return@use null
            val reader = readers.next()
            try {
                reader.input = stream
                val width = reader.getWidth(0)
                val height = reader.getHeight(0)
                val step = maxOf(1, maxOf(width, height) / QUICK_VIEW_PICTURE_SIDE)
                val param = reader.defaultReadParam
                param.setSourceSubsampling(step, step, 0, 0)
                QuickViewContent.Picture(reader.read(0, param), width, height)
            } finally {
                reader.dispose()
            }
        }
    }
}.getOrNull()
