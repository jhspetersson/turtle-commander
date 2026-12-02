package io.github.jhspetersson.turtlecommander.vfs

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path

class PakDroppedEntryTest {

    private lateinit var pakPath: Path
    private var vfs: PakVirtualFileSystem? = null

    @After
    fun tearDown() {
        vfs?.close()
        if (::pakPath.isInitialized) Files.deleteIfExists(pakPath)
    }

    private class Entry(val name: String, val bytes: ByteArray, val offsetShift: Int = 0)

    private fun leInt32(value: Int): ByteArray =
        ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(value).array()

    private fun open(entries: List<Entry>): PakVirtualFileSystem {
        val data = ByteArrayOutputStream()
        val directory = ByteArrayOutputStream()
        for (entry in entries) {
            val offset = 12 + data.size() + entry.offsetShift
            data.write(entry.bytes)
            directory.write(entry.name.toByteArray(Charsets.US_ASCII).copyOf(56))
            directory.write(leInt32(offset))
            directory.write(leInt32(entry.bytes.size))
        }
        val out = ByteArrayOutputStream()
        out.write("PACK".toByteArray(Charsets.US_ASCII))
        out.write(leInt32(12 + data.size()))
        out.write(leInt32(directory.size()))
        out.write(data.toByteArray())
        out.write(directory.toByteArray())
        pakPath = Files.createTempFile("test-pak-dropped-", ".pak")
        Files.write(pakPath, out.toByteArray())
        return PakVirtualFileSystem(pakPath).also { vfs = it }
    }

    private fun assertEditIsNotSaved(opened: PakVirtualFileSystem) {
        val original = Files.readAllBytes(pakPath)
        Files.writeString(opened.getPath("/b.txt"), "edited")
        opened.flush()
        assertArrayEquals(original, Files.readAllBytes(pakPath))
    }

    @Test
    fun `a repeated name makes the archive read-only`() {
        val opened = open(
            listOf(
                Entry("a.txt", "first".toByteArray()),
                Entry("a.txt", "second one".toByteArray()),
                Entry("b.txt", "b".toByteArray()),
            ),
        )

        assertEquals(listOf("a.txt"), opened.unextractableEntries)
        assertTrue(opened.isReadOnly)
        opened.materialize(opened.getPath("/a.txt"))
        assertEquals("second one", Files.readString(opened.getPath("/a.txt")))
        assertEditIsNotSaved(opened)
    }

    @Test
    fun `an entry whose data lies outside the file makes the archive read-only`() {
        val opened = open(
            listOf(
                Entry("b.txt", "b".toByteArray()),
                Entry("lost.bin", "gone".toByteArray(), offsetShift = 100_000),
            ),
        )

        assertEquals(listOf("lost.bin"), opened.unextractableEntries)
        assertTrue(opened.isReadOnly)
        assertEditIsNotSaved(opened)
    }
}
