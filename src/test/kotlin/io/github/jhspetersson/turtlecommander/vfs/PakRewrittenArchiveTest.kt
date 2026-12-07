package io.github.jhspetersson.turtlecommander.vfs

import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

class PakRewrittenArchiveTest {

    private var vfs: PakVirtualFileSystem? = null
    private var pakPath: Path? = null

    @After
    fun tearDown() {
        vfs?.close()
        pakPath?.let { Files.deleteIfExists(it) }
    }

    private fun leInt32(value: Int): ByteArray =
        ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(value).array()

    private fun pakBytes(files: Map<String, ByteArray>): ByteArray {
        val data = ByteArrayOutputStream()
        val directory = ByteArrayOutputStream()
        for ((name, bytes) in files) {
            val offset = 12 + data.size()
            data.write(bytes)
            val nameField = ByteArray(56)
            val nameBytes = name.toByteArray(StandardCharsets.US_ASCII)
            System.arraycopy(nameBytes, 0, nameField, 0, nameBytes.size)
            directory.write(nameField)
            directory.write(leInt32(offset))
            directory.write(leInt32(bytes.size))
        }
        val out = ByteArrayOutputStream()
        out.write("PACK".toByteArray(StandardCharsets.US_ASCII))
        out.write(leInt32(12 + data.size()))
        out.write(leInt32(directory.size()))
        out.write(data.toByteArray())
        out.write(directory.toByteArray())
        return out.toByteArray()
    }

    @Test
    fun `entry is not read from an archive that another program rewrote`() {
        val path = Files.createTempFile("pak-rewritten-", ".pak").also { pakPath = it }
        Files.write(path, pakBytes(linkedMapOf("a.txt" to "aaaa".toByteArray(), "b.txt" to "bbbb".toByteArray())))
        val opened = PakVirtualFileSystem(path).also { vfs = it }
        val file = opened.getPath("/b.txt")
        Files.write(path, pakBytes(linkedMapOf("long.txt" to "XXXXXXXXXXXXXXXX".toByteArray(), "b.txt" to "bbbb".toByteArray())))

        val thrown = runCatching { opened.materialize(file) }.exceptionOrNull()

        assertNotNull("reading by offset from a rewritten archive must be refused", thrown)
        assertTrue(thrown is IOException)
        assertFalse("XXXX" == Files.readString(file))
    }
}
