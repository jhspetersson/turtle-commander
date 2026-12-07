package io.github.jhspetersson.turtlecommander.ui

import io.github.jhspetersson.turtlecommander.model.FileEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.awt.image.BufferedImage
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO

class QuickViewContentTest {

    @get:Rule
    val temp = TemporaryFolder()

    private fun entryOf(path: Path): FileEntry = FileEntry(
        name = path.fileName.toString(),
        path = path,
        isDirectory = Files.isDirectory(path),
        size = if (Files.isRegularFile(path)) Files.size(path) else 0L,
        lastModified = null,
        permissions = "",
    )

    private fun file(name: String, bytes: ByteArray): Path = Files.write(temp.root.toPath().resolve(name), bytes)

    @Test
    fun `text file is shown with unified line breaks`() {
        val content = loadQuickViewContent(entryOf(file("notes.txt", "one\r\ntwo\r\n".toByteArray())))

        assertEquals(QuickViewContent.Text("one\ntwo\n", truncated = false), content)
    }

    @Test
    fun `text beyond the limit is cut and marked`() {
        val bytes = ByteArray(QUICK_VIEW_TEXT_LIMIT + 10) { 'a'.code.toByte() }

        val content = loadQuickViewContent(entryOf(file("big.log", bytes))) as QuickViewContent.Text

        assertTrue(content.truncated)
        assertEquals(QUICK_VIEW_TEXT_LIMIT, content.text.length)
    }

    @Test
    fun `multibyte character split by the limit does not make the text binary`() {
        val bytes = ByteArray(QUICK_VIEW_TEXT_LIMIT - 1) { 'a'.code.toByte() } + "é".toByteArray() + "tail".toByteArray()

        val content = loadQuickViewContent(entryOf(file("split.txt", bytes))) as QuickViewContent.Text

        assertTrue(content.truncated)
        assertEquals(QUICK_VIEW_TEXT_LIMIT - 1, content.text.length)
    }

    @Test
    fun `utf-16 text with a byte order mark is decoded`() {
        val bytes = byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + "hello".toByteArray(Charsets.UTF_16LE)

        val content = loadQuickViewContent(entryOf(file("wide.txt", bytes)))

        assertEquals(QuickViewContent.Text("hello", truncated = false), content)
    }

    @Test
    fun `file with zero bytes is reported as binary`() {
        val content = loadQuickViewContent(entryOf(file("blob.dat", byteArrayOf(1, 0, 2, 0))))

        assertEquals(QuickViewContent.Message(QUICK_VIEW_BINARY), content)
    }

    @Test
    fun `picture is decoded with its original size`() {
        val path = temp.root.toPath().resolve("dot.png")
        ImageIO.write(BufferedImage(30, 20, BufferedImage.TYPE_INT_RGB), "png", path.toFile())

        val content = loadQuickViewContent(entryOf(path)) as QuickViewContent.Picture

        assertEquals(30, content.width)
        assertEquals(20, content.height)
        assertEquals(30, content.image.width)
    }

    @Test
    fun `broken picture falls back to the binary message`() {
        val content = loadQuickViewContent(entryOf(file("broken.png", byteArrayOf(0, 1, 2, 3))))

        assertEquals(QuickViewContent.Message(QUICK_VIEW_BINARY), content)
    }

    @Test
    fun `folder is summarized by its direct children`() {
        val folder = temp.newFolder("docs").toPath()
        Files.createDirectory(folder.resolve("sub"))
        Files.write(folder.resolve("a.txt"), byteArrayOf(1))
        Files.write(folder.resolve("b.txt"), byteArrayOf(1))

        assertEquals(QuickViewContent.Folder(folders = 1, files = 2, complete = true), loadQuickViewContent(entryOf(folder)))
    }

    @Test
    fun `missing file yields a message instead of an exception`() {
        val missing = temp.root.toPath().resolve("gone.txt")
        val entry = FileEntry(name = "gone.txt", path = missing, isDirectory = false, size = 0, lastModified = null, permissions = "")

        val content = loadQuickViewContent(entry) as QuickViewContent.Message

        assertTrue(content.text.startsWith("Cannot read gone.txt"))
        assertFalse(content.text == QUICK_VIEW_BINARY)
    }
}
