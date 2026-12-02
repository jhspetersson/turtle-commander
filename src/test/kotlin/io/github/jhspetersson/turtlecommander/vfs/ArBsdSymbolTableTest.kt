package io.github.jhspetersson.turtlecommander.vfs

import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path

class ArBsdSymbolTableTest {

    private lateinit var dir: Path

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("ar-bsd-symtab-")
    }

    @After
    fun tearDown() {
        dir.toFile().deleteRecursively()
    }

    private fun header(name: String, size: Int): ByteArray =
        (name.padEnd(16) + "0".padEnd(12) + "0".padEnd(6) + "0".padEnd(6) + "100644".padEnd(8) +
            size.toString().padEnd(10) + "`\n").toByteArray(Charsets.US_ASCII)

    private fun padded(body: ByteArray): ByteArray =
        if (body.size % 2 == 1) body + byteArrayOf('\n'.code.toByte()) else body

    private fun member(name: String, data: ByteArray): ByteArray = header(name, data.size) + padded(data)

    private fun longNameMember(name: String, nameFieldLength: Int, data: ByteArray): ByteArray {
        val nameBytes = name.toByteArray(Charsets.US_ASCII).copyOf(nameFieldLength)
        return header("#1/$nameFieldLength", nameFieldLength + data.size) + padded(nameBytes + data)
    }

    private fun table(symbols: List<Pair<String, Int>>, wide: Boolean): ByteArray {
        val width = if (wide) 8 else 4
        val strings = symbols.flatMap { it.first.toByteArray(Charsets.US_ASCII).toList() + 0.toByte() }.toByteArray()
        val buffer = ByteBuffer.allocate(width + symbols.size * 2 * width + width + strings.size)
            .order(ByteOrder.LITTLE_ENDIAN)
        fun put(value: Int) {
            if (wide) buffer.putLong(value.toLong()) else buffer.putInt(value)
        }
        put(symbols.size * 2 * width)
        var stringOffset = 0
        for ((name, offset) in symbols) {
            put(stringOffset)
            put(offset)
            stringOffset += name.length + 1
        }
        put(strings.size)
        buffer.put(strings)
        return buffer.array()
    }

    private val util = "util object".toByteArray()
    private val main = "main object bytes".toByteArray()

    private fun library(wide: Boolean): Path {
        val tableName = if (wide) "__.SYMDEF_64 SORTED" else "__.SYMDEF SORTED"
        val nameField = if (wide) 24 else 20
        val symbols = listOf("_main", "_util_fn", "_util_other")
        val placeholder = longNameMember(tableName, nameField, table(symbols.map { it to 0 }, wide))
        val utilOffset = 8 + placeholder.size
        val mainOffset = utilOffset + member("util.o", util).size
        val offsets = listOf(mainOffset, utilOffset, utilOffset)
        val path = dir.resolve(if (wide) "libbsd64.a" else "libbsd.a")
        Files.write(
            path,
            "!<arch>\n".toByteArray(Charsets.US_ASCII) +
                longNameMember(tableName, nameField, table(symbols.zip(offsets), wide)) +
                member("util.o", util) + member("main.o", main),
        )
        return path
    }

    private class RawMember(val offset: Int, val name: String, val data: ByteArray)

    private fun rawMembers(path: Path): List<RawMember> {
        val bytes = Files.readAllBytes(path)
        val members = mutableListOf<RawMember>()
        var position = 8
        while (position + 60 <= bytes.size) {
            val text = String(bytes, position, 60, Charsets.US_ASCII)
            val size = text.substring(48, 58).trim().toInt()
            var name = text.substring(0, 16).trim().removeSuffix("/")
            var dataStart = position + 60
            var dataLength = size
            if (name.startsWith("#1/")) {
                val nameLength = name.removePrefix("#1/").toInt()
                name = String(bytes, dataStart, nameLength, Charsets.US_ASCII).trimEnd('\u0000')
                dataStart += nameLength
                dataLength -= nameLength
            }
            members += RawMember(position, name, bytes.copyOfRange(dataStart, dataStart + dataLength))
            position += 60 + size
            position += position % 2
        }
        return members
    }

    private fun symbolOwners(path: Path, wide: Boolean): Map<String, String> {
        val members = rawMembers(path)
        val data = members.first { it.name.startsWith("__.SYMDEF") }.data
        val buffer = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        fun next(): Int = if (wide) buffer.long.toInt() else buffer.int
        val count = next() / (if (wide) 16 else 8)
        val entries = List(count) { next() to next() }
        next()
        val stringsStart = buffer.position()
        return entries.associate { (stringOffset, memberOffset) ->
            var end = stringsStart + stringOffset
            while (data[end] != 0.toByte()) end++
            String(data, stringsStart + stringOffset, end - stringsStart - stringOffset, Charsets.US_ASCII) to
                members.first { it.offset == memberOffset }.name
        }
    }

    @Test
    fun `members with padded bsd names are shown by their plain names`() = runBlocking {
        val archive = dir.resolve("libpadded.a")
        Files.write(
            archive,
            "!<arch>\n".toByteArray(Charsets.US_ASCII) + longNameMember("util.o", 8, util) +
                longNameMember("a long member name.o", 24, main),
        )

        ArVirtualFileSystem(archive).use { vfs ->
            assertFalse(vfs.isReadOnly)
            assertEquals(
                listOf("a long member name.o", "util.o"),
                vfs.listFiles(vfs.root).map { it.name }.filter { it != ".." }.sorted(),
            )
            assertArrayEquals(util, Files.readAllBytes(vfs.root.resolve("util.o")))
        }
    }

    @Test
    fun `a bsd symbol table is not shown as a member`() = runBlocking {
        ArVirtualFileSystem(library(wide = false)).use { vfs ->
            assertFalse(vfs.isReadOnly)
            assertEquals(listOf("main.o", "util.o"), vfs.listFiles(vfs.root).map { it.name }.filter { it != ".." }.sorted())
        }
    }

    @Test
    fun `a bsd symbol table follows its members through a rename`() = runBlocking {
        val archive = library(wide = false)

        ArVirtualFileSystem(archive).use { vfs ->
            vfs.renameFile(vfs.root.resolve("util.o"), "a much longer utility name.o")
        }

        assertEquals(
            listOf("__.SYMDEF SORTED", "a much longer utility name.o", "main.o"),
            rawMembers(archive).map { it.name },
        )
        assertEquals(
            mapOf(
                "_main" to "main.o",
                "_util_fn" to "a much longer utility name.o",
                "_util_other" to "a much longer utility name.o",
            ),
            symbolOwners(archive, wide = false),
        )
        assertArrayEquals(main, rawMembers(archive).first { it.name == "main.o" }.data)
    }

    @Test
    fun `a 64-bit bsd symbol table follows its members through a rename`() = runBlocking {
        val archive = library(wide = true)

        ArVirtualFileSystem(archive).use { vfs ->
            vfs.renameFile(vfs.root.resolve("util.o"), "a much longer utility name.o")
        }

        assertEquals(
            mapOf(
                "_main" to "main.o",
                "_util_fn" to "a much longer utility name.o",
                "_util_other" to "a much longer utility name.o",
            ),
            symbolOwners(archive, wide = true),
        )
    }

    @Test
    fun `deleting a member drops only its symbols from a bsd table`() {
        val archive = library(wide = false)

        ArVirtualFileSystem(archive).use { vfs ->
            Files.delete(vfs.root.resolve("main.o"))
            vfs.flush()
        }

        assertEquals(mapOf("_util_fn" to "util.o", "_util_other" to "util.o"), symbolOwners(archive, wide = false))
    }

    @Test
    fun `changing a member drops the bsd table instead of leaving it stale`() {
        val archive = library(wide = false)

        ArVirtualFileSystem(archive).use { vfs ->
            Files.writeString(vfs.root.resolve("main.o"), "a different object")
            vfs.flush()
        }

        assertEquals(listOf("main.o", "util.o"), rawMembers(archive).map { it.name }.sorted())
    }
}
