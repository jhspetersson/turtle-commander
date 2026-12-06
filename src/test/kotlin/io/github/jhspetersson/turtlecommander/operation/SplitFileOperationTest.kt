package io.github.jhspetersson.turtlecommander.operation

import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.Path

class SplitFileOperationTest {

    private val tempFiles = mutableListOf<Path>()

    @After
    fun cleanup() {
        for (path in tempFiles.reversed()) {
            if (Files.isDirectory(path)) {
                Files.walk(path).sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
            } else {
                Files.deleteIfExists(path)
            }
        }
    }

    private fun createTempFile(content: ByteArray): Path {
        val file = Files.createTempFile("split-test-", ".dat")
        Files.write(file, content)
        tempFiles.add(file)
        return file
    }

    private fun createTempDir(): Path {
        val dir = Files.createTempDirectory("split-test-out-")
        tempFiles.add(dir)
        return dir
    }

    @Test
    fun `split file into multiple chunks`() {
        val data = ByteArray(1000) { it.toByte() }
        val source = createTempFile(data)
        val targetDir = createTempDir()

        SplitFileOperation.split(source, targetDir, 400, { _, _, _, _ -> }, { false })

        assertTrue(Files.exists(targetDir.resolve("${source.fileName}.001")))
        assertTrue(Files.exists(targetDir.resolve("${source.fileName}.002")))
        assertTrue(Files.exists(targetDir.resolve("${source.fileName}.003")))
        assertFalse(Files.exists(targetDir.resolve("${source.fileName}.004")))

        assertEquals(400, Files.size(targetDir.resolve("${source.fileName}.001")))
        assertEquals(400, Files.size(targetDir.resolve("${source.fileName}.002")))
        assertEquals(200, Files.size(targetDir.resolve("${source.fileName}.003")))
    }

    @Test
    fun `split creates CRC file`() {
        val data = ByteArray(100) { it.toByte() }
        val source = createTempFile(data)
        val targetDir = createTempDir()

        SplitFileOperation.split(source, targetDir, 50, { _, _, _, _ -> }, { false })

        val crcFile = targetDir.resolve("${source.fileName}.crc")
        assertTrue(Files.exists(crcFile))

        val crcContent = Files.readString(crcFile)
        assertTrue(crcContent.contains("filename=${source.fileName}"))
        assertTrue(crcContent.contains("size=100"))
        assertTrue(crcContent.contains("crc32="))
    }

    @Test
    fun `split file smaller than chunk size creates single chunk`() {
        val data = ByteArray(50) { it.toByte() }
        val source = createTempFile(data)
        val targetDir = createTempDir()

        SplitFileOperation.split(source, targetDir, 1000, { _, _, _, _ -> }, { false })

        assertTrue(Files.exists(targetDir.resolve("${source.fileName}.001")))
        assertFalse(Files.exists(targetDir.resolve("${source.fileName}.002")))
        assertEquals(50, Files.size(targetDir.resolve("${source.fileName}.001")))
    }

    @Test
    fun `split file exactly matching chunk size`() {
        val data = ByteArray(400) { it.toByte() }
        val source = createTempFile(data)
        val targetDir = createTempDir()

        SplitFileOperation.split(source, targetDir, 200, { _, _, _, _ -> }, { false })

        assertTrue(Files.exists(targetDir.resolve("${source.fileName}.001")))
        assertTrue(Files.exists(targetDir.resolve("${source.fileName}.002")))
        assertFalse(Files.exists(targetDir.resolve("${source.fileName}.003")))
        assertEquals(200, Files.size(targetDir.resolve("${source.fileName}.001")))
        assertEquals(200, Files.size(targetDir.resolve("${source.fileName}.002")))
    }

    @Test
    fun `split empty file progress does not produce NaN`() {
        val source = createTempFile(ByteArray(0))
        val targetDir = createTempDir()
        val fractions = mutableListOf<Double>()

        SplitFileOperation.split(source, targetDir, 100, { _, _, bytesWritten, totalBytes ->
            val fraction = if (totalBytes > 0) bytesWritten.toDouble() / totalBytes else 1.0
            fractions.add(fraction)
        }, { false })

        assertTrue("Should have progress callbacks", fractions.isNotEmpty())
        for (f in fractions) {
            assertFalse("Fraction should not be NaN", f.isNaN())
            assertFalse("Fraction should not be infinite", f.isInfinite())
        }
    }

    @Test
    fun `split empty file creates one empty chunk and CRC file`() {
        val source = createTempFile(ByteArray(0))
        val targetDir = createTempDir()

        SplitFileOperation.split(source, targetDir, 100, { _, _, _, _ -> }, { false })

        // Zero-byte file should still produce a single empty chunk
        assertTrue(Files.exists(targetDir.resolve("${source.fileName}.001")))
        assertEquals(0, Files.size(targetDir.resolve("${source.fileName}.001")))
        assertFalse(Files.exists(targetDir.resolve("${source.fileName}.002")))
        // CRC file is still written
        assertTrue(Files.exists(targetDir.resolve("${source.fileName}.crc")))
    }

    @Test
    fun `split and combine empty file round-trip`() {
        val source = createTempFile(ByteArray(0))
        val targetDir = createTempDir()

        SplitFileOperation.split(source, targetDir, 100, { _, _, _, _ -> }, { false })

        val crcInfo = CombineFilesOperation.parseCrcFile(targetDir.resolve("${source.fileName}.crc"))
        val chunks = CombineFilesOperation.findChunkFiles(targetDir, crcInfo.filename)
        assertEquals(1, chunks.size)
        val combined = targetDir.resolve(crcInfo.filename)

        CombineFilesOperation.combine(chunks, combined, crcInfo.size, crcInfo.crc32, { _, _, _, _ -> }, { false })

        assertArrayEquals(ByteArray(0), Files.readAllBytes(combined))
    }

    @Test
    fun `split reports progress`() {
        val data = ByteArray(300) { it.toByte() }
        val source = createTempFile(data)
        val targetDir = createTempDir()
        val progressCalls = mutableListOf<Pair<Int, Int>>()

        SplitFileOperation.split(source, targetDir, 100, { chunkIndex, totalChunks, _, _ ->
            progressCalls.add(chunkIndex to totalChunks)
        }, { false })

        assertTrue(progressCalls.isNotEmpty())
        assertTrue(progressCalls.all { it.second == 3 })
        assertTrue(progressCalls.any { it.first == 1 })
        assertTrue(progressCalls.any { it.first == 2 })
        assertTrue(progressCalls.any { it.first == 3 })
    }

    @Test
    fun `split can be cancelled`() {
        val data = ByteArray(10000) { it.toByte() }
        val source = createTempFile(data)
        val targetDir = createTempDir()
        var chunksSeen = 0

        SplitFileOperation.split(source, targetDir, 100, { chunkIndex, _, _, _ ->
            chunksSeen = chunkIndex
        }, { chunksSeen >= 2 })

        // Should have stopped before writing all 100 chunks
        assertTrue(chunksSeen < 100)
    }

    @Test
    fun `split cancellation cleans up partial chunk files`() {
        val data = ByteArray(10000) { it.toByte() }
        val source = createTempFile(data)
        val targetDir = createTempDir()
        var chunksSeen = 0

        SplitFileOperation.split(source, targetDir, 100, { chunkIndex, _, _, _ ->
            chunksSeen = chunkIndex
        }, { chunksSeen >= 2 })

        // All chunk files and CRC file should be cleaned up on cancellation
        val remainingFiles = Files.list(targetDir).use { it.toList() }
        assertEquals("Cancelled split should clean up partial files", 0, remainingFiles.size)
    }

    @Test
    fun `split uses 4-digit extensions for more than 999 chunks`() {
        val data = ByteArray(1001) { it.toByte() }
        val source = createTempFile(data)
        val targetDir = createTempDir()

        SplitFileOperation.split(source, targetDir, 1, { _, _, _, _ -> }, { false })

        assertTrue(Files.exists(targetDir.resolve("${source.fileName}.0001")))
        assertTrue(Files.exists(targetDir.resolve("${source.fileName}.1001")))
    }

    @Test
    fun `split and combine round-trip preserves data`() {
        val data = ByteArray(2500) { (it * 37).toByte() }
        val source = createTempFile(data)
        val targetDir = createTempDir()

        SplitFileOperation.split(source, targetDir, 800, { _, _, _, _ -> }, { false })

        val crcInfo = CombineFilesOperation.parseCrcFile(targetDir.resolve("${source.fileName}.crc"))
        val chunks = CombineFilesOperation.findChunkFiles(targetDir, crcInfo.filename)
        val combined = targetDir.resolve(crcInfo.filename)

        CombineFilesOperation.combine(chunks, combined, crcInfo.size, crcInfo.crc32, { _, _, _, _ -> }, { false })

        assertArrayEquals(data, Files.readAllBytes(combined))
    }

    @Test
    fun `cancelled split preserves a pre-existing chunk set`() {
        val data = ByteArray(10000) { it.toByte() }
        val source = createTempFile(data)
        val targetDir = createTempDir()
        val name = source.fileName.toString()
        val old1 = "old chunk one".toByteArray()
        val old2 = "old chunk two".toByteArray()
        val oldCrc = "filename=$name\nsize=26\ncrc32=DEADBEEF\n".toByteArray()
        Files.write(targetDir.resolve("$name.001"), old1)
        Files.write(targetDir.resolve("$name.002"), old2)
        Files.write(targetDir.resolve("$name.crc"), oldCrc)
        var chunksSeen = 0

        SplitFileOperation.split(source, targetDir, 100, { chunkIndex, _, _, _ ->
            chunksSeen = chunkIndex
        }, { chunksSeen >= 3 })

        assertArrayEquals(old1, Files.readAllBytes(targetDir.resolve("$name.001")))
        assertArrayEquals(old2, Files.readAllBytes(targetDir.resolve("$name.002")))
        assertArrayEquals(oldCrc, Files.readAllBytes(targetDir.resolve("$name.crc")))
        val names = Files.list(targetDir).use { s -> s.map { it.fileName.toString() }.sorted().toList() }
        assertEquals(listOf("$name.001", "$name.002", "$name.crc"), names)
    }

    @Test
    fun `successful split replaces a pre-existing chunk set`() {
        val data = ByteArray(1000) { it.toByte() }
        val source = createTempFile(data)
        val targetDir = createTempDir()
        val name = source.fileName.toString()
        Files.write(targetDir.resolve("$name.001"), "stale".toByteArray())
        Files.write(targetDir.resolve("$name.crc"), "stale".toByteArray())

        SplitFileOperation.split(source, targetDir, 400, { _, _, _, _ -> }, { false })

        assertArrayEquals(data.copyOfRange(0, 400), Files.readAllBytes(targetDir.resolve("$name.001")))
        assertArrayEquals(data.copyOfRange(400, 800), Files.readAllBytes(targetDir.resolve("$name.002")))
        assertArrayEquals(data.copyOfRange(800, 1000), Files.readAllBytes(targetDir.resolve("$name.003")))
        val crc = CombineFilesOperation.parseCrcFile(targetDir.resolve("$name.crc"))
        assertEquals(1000L, crc.size)
        val names = Files.list(targetDir).use { s -> s.map { it.fileName.toString() }.sorted().toList() }
        assertEquals(listOf("$name.001", "$name.002", "$name.003", "$name.crc"), names)
    }

    @Test
    fun `successful split removes stale higher-numbered chunks of a previous larger set`() {
        val data = ByteArray(1000) { it.toByte() }
        val source = createTempFile(data)
        val targetDir = createTempDir()
        val name = source.fileName.toString()
        for (i in 1..10) {
            Files.write(targetDir.resolve("$name.${i.toString().padStart(3, '0')}"), "stale $i".toByteArray())
        }
        Files.write(targetDir.resolve("$name.1000"), "stale wide".toByteArray())
        Files.write(targetDir.resolve("$name.txt"), "unrelated".toByteArray())
        Files.write(targetDir.resolve("other.004"), "unrelated".toByteArray())

        SplitFileOperation.split(source, targetDir, 400, { _, _, _, _ -> }, { false })

        val names = Files.list(targetDir).use { s -> s.map { it.fileName.toString() }.sorted().toList() }
        assertEquals(
            listOf("$name.001", "$name.002", "$name.003", "$name.crc", "$name.1000", "$name.txt", "other.004").sorted(),
            names,
        )
        assertEquals(3, CombineFilesOperation.findChunkFiles(targetDir, name).size)
    }

    @Test
    fun `successful split leaves unrelated numeric siblings alone`() {
        val targetDir = createTempDir()
        val source = targetDir.resolve("report")
        Files.write(source, ByteArray(10))
        Files.write(targetDir.resolve("report.2024"), "annual".toByteArray())
        Files.write(targetDir.resolve("report.007"), "gap".toByteArray())
        Files.write(targetDir.resolve("report.001"), "old".toByteArray())

        SplitFileOperation.split(source, targetDir, 100, { _, _, _, _ -> }, { false })

        assertEquals("annual", Files.readString(targetDir.resolve("report.2024")))
        assertEquals("gap", Files.readString(targetDir.resolve("report.007")))
        assertEquals(10L, Files.size(targetDir.resolve("report.001")))
    }

    @Test
    fun `successful split removes every chunk of the previous set recorded in the crc file`() {
        val targetDir = createTempDir()
        val source = targetDir.resolve("data.bin")
        Files.write(source, ByteArray(1000))
        for (i in listOf(1, 2, 3, 5)) {
            Files.write(targetDir.resolve("data.bin.${i.toString().padStart(3, '0')}"), "old $i".toByteArray())
        }
        Files.writeString(targetDir.resolve("data.bin.crc"), "filename=data.bin\nsize=5000\ncrc32=00000000\nparts=5\n")

        SplitFileOperation.split(source, targetDir, 400, { _, _, _, _ -> }, { false })

        val names = Files.list(targetDir).use { s -> s.map { it.fileName.toString() }.sorted().toList() }
        assertEquals(listOf("data.bin", "data.bin.001", "data.bin.002", "data.bin.003", "data.bin.crc"), names)
    }

    @Test
    fun `crc file records the part count`() {
        val source = createTempFile(ByteArray(1000))
        val targetDir = createTempDir()
        val name = source.fileName.toString()

        SplitFileOperation.split(source, targetDir, 400, { _, _, _, _ -> }, { false })

        assertEquals(3, SplitFileOperation.readRecordedParts(targetDir.resolve("$name.crc")))
        assertEquals(1000L, CombineFilesOperation.parseCrcFile(targetDir.resolve("$name.crc")).size)
    }

    @Test
    fun `existingChunkFiles follows the recorded set past a gap and ignores unrelated numeric siblings`() {
        val targetDir = createTempDir()
        Files.write(targetDir.resolve("report.001"), byteArrayOf(1))
        Files.write(targetDir.resolve("report.002"), byteArrayOf(2))
        Files.write(targetDir.resolve("report.004"), byteArrayOf(4))
        Files.write(targetDir.resolve("report.2024"), byteArrayOf(9))
        Files.writeString(targetDir.resolve("report.crc"), "filename=report\nsize=4\ncrc32=00000000\nparts=4\n")

        val found = SplitFileOperation.existingChunkFiles(targetDir, "report").map { it.fileName.toString() }.sorted()

        assertEquals(listOf("report.001", "report.002", "report.004", "report.crc"), found)
    }

    @Test
    fun `split fails when the source shrinks mid-split and leaves nothing behind`() {
        val targetDir = createTempDir()
        val source = targetDir.resolve("big.bin")
        Files.write(source, ByteArray(2 * 1024 * 1024))
        var truncated = false
        var polls = 0
        try {
            SplitFileOperation.split(
                sourceFile = source,
                targetDirectory = targetDir,
                chunkSize = 16 * 1024,
                onProgress = { chunkIndex, _, _, _ ->
                    if (!truncated && chunkIndex == 2) {
                        truncated = true
                        RandomAccessFile(source.toFile(), "rw").use { it.setLength(96 * 1024) }
                    }
                },
                isCancelled = { polls++ > 10_000 },
            )
            fail("Expected the shrunken source to abort the split")
        } catch (_: IOException) {
        }
        assertTrue(truncated)
        assertTrue("split must stop on its own, not through the cancellation guard", polls <= 10_000)
        val names = Files.list(targetDir).use { s -> s.map { it.fileName.toString() }.toList() }
        assertEquals(listOf("big.bin"), names)
    }

    @Test
    fun `split rejects a non-positive chunk size before touching the target directory`() {
        val source = createTempFile(ByteArray(100))
        val targetDir = createTempDir().resolve("out")
        for (chunkSize in listOf(0L, -1L)) {
            try {
                SplitFileOperation.split(source, targetDir, chunkSize, { _, _, _, _ -> }, { false })
                fail("Expected chunk size $chunkSize to be rejected")
            } catch (_: IllegalArgumentException) {
            }
        }
        assertTrue(Files.notExists(targetDir))
    }

    @Test
    fun `split returns the number of chunks written`() {
        val source = createTempFile(ByteArray(1000))
        val targetDir = createTempDir()
        assertEquals(3, SplitFileOperation.split(source, targetDir, 400, { _, _, _, _ -> }, { false }))
        assertEquals(1, SplitFileOperation.split(createTempFile(ByteArray(0)), createTempDir(), 400, { _, _, _, _ -> }, { false }))
        assertEquals(0, SplitFileOperation.split(source, createTempDir(), 400, { _, _, _, _ -> }, { true }))
    }

    @Test
    fun `re-split of an empty file over an existing chunk succeeds`() {
        val source = createTempFile(ByteArray(0))
        val targetDir = createTempDir()
        val name = source.fileName.toString()
        Files.write(targetDir.resolve("$name.001"), "stale".toByteArray())

        SplitFileOperation.split(source, targetDir, 100, { _, _, _, _ -> }, { false })

        assertEquals(0L, Files.size(targetDir.resolve("$name.001")))
        assertTrue(Files.exists(targetDir.resolve("$name.crc")))
    }

    @Test
    fun `existingChunkFiles lists numbered chunks and crc of the base name only`() {
        val targetDir = createTempDir()
        val name = "archive.bin"
        Files.write(targetDir.resolve("$name.001"), byteArrayOf(1))
        Files.write(targetDir.resolve("$name.0002"), byteArrayOf(2))
        Files.write(targetDir.resolve("$name.crc"), byteArrayOf(3))
        Files.write(targetDir.resolve("$name.001.part"), byteArrayOf(4))
        Files.write(targetDir.resolve("$name.txt"), byteArrayOf(5))
        Files.write(targetDir.resolve("$name.1"), byteArrayOf(6))
        Files.write(targetDir.resolve("other.001"), byteArrayOf(7))
        Files.write(targetDir.resolve(name), byteArrayOf(8))

        val found = SplitFileOperation.existingChunkFiles(targetDir, name).map { it.fileName.toString() }.sorted()

        assertEquals(listOf("$name.0002", "$name.001", "$name.crc").sorted(), found)
    }

    @Test
    fun `existingChunkFiles is empty for a missing directory`() {
        val targetDir = createTempDir().resolve("missing")

        assertTrue(SplitFileOperation.existingChunkFiles(targetDir, "x").isEmpty())
    }

    @Test
    fun `a split that cannot publish every chunk leaves the pre-existing set as it was`() {
        val source = createTempFile(ByteArray(250) { it.toByte() })
        val targetDir = createTempDir()
        val name = source.fileName.toString()
        val old1 = "old chunk one".toByteArray()
        val oldCrc = "filename=$name\nsize=13\ncrc32=DEADBEEF\nparts=1\n".toByteArray()
        Files.write(targetDir.resolve("$name.001"), old1)
        Files.write(targetDir.resolve("$name.crc"), oldCrc)
        val blocker = Files.createDirectory(targetDir.resolve("$name.002"))
        Files.writeString(blocker.resolve("keep.txt"), "keep")

        try {
            SplitFileOperation.split(source, targetDir, 100, { _, _, _, _ -> }, { false })
            fail("the split must fail when a chunk cannot be published")
        } catch (_: java.io.IOException) {
        }

        assertArrayEquals(old1, Files.readAllBytes(targetDir.resolve("$name.001")))
        assertArrayEquals(oldCrc, Files.readAllBytes(targetDir.resolve("$name.crc")))
        val names = Files.list(targetDir).use { s -> s.map { it.fileName.toString() }.sorted().toList() }
        assertEquals(listOf("$name.001", "$name.002", "$name.crc"), names)
        assertEquals("keep", Files.readString(blocker.resolve("keep.txt")))
    }

    @Test
    fun `a split leaves files that happen to carry its staging names alone`() {
        val source = createTempFile(ByteArray(250) { it.toByte() })
        val targetDir = createTempDir()
        val name = source.fileName.toString()
        Files.writeString(targetDir.resolve("$name.001"), "old chunk one")
        Files.writeString(targetDir.resolve("$name.crc"), "filename=$name\nsize=13\ncrc32=DEADBEEF\nparts=1\n")
        Files.writeString(targetDir.resolve("$name.001.tc-old"), "a backup of mine")
        Files.writeString(targetDir.resolve("$name.crc.tc-old"), "another backup")
        Files.writeString(targetDir.resolve("$name.002.part"), "a download in progress")

        SplitFileOperation.split(source, targetDir, 100, { _, _, _, _ -> }, { false })

        assertEquals("a backup of mine", Files.readString(targetDir.resolve("$name.001.tc-old")))
        assertEquals("another backup", Files.readString(targetDir.resolve("$name.crc.tc-old")))
        assertEquals("a download in progress", Files.readString(targetDir.resolve("$name.002.part")))
        val names = Files.list(targetDir).use { s -> s.map { it.fileName.toString() }.sorted().toList() }
        assertEquals(
            listOf("$name.001", "$name.001.tc-old", "$name.002", "$name.002.part", "$name.003", "$name.crc", "$name.crc.tc-old"),
            names,
        )
    }

    @Test
    fun `a canceled split leaves a file that happens to carry a staging name alone`() {
        val source = createTempFile(ByteArray(10000) { it.toByte() })
        val targetDir = createTempDir()
        val name = source.fileName.toString()
        Files.writeString(targetDir.resolve("$name.001.part"), "a download in progress")
        var chunksSeen = 0

        SplitFileOperation.split(source, targetDir, 100, { chunkIndex, _, _, _ -> chunksSeen = chunkIndex }, { chunksSeen >= 3 })

        assertEquals("a download in progress", Files.readString(targetDir.resolve("$name.001.part")))
        assertEquals(1L, Files.list(targetDir).use { it.count() })
    }

    @Test
    fun `a split canceled after the last byte was written publishes nothing`() {
        val source = createTempFile(ByteArray(250) { it.toByte() })
        val targetDir = createTempDir()
        val name = source.fileName.toString()
        val old1 = "old chunk one".toByteArray()
        Files.write(targetDir.resolve("$name.001"), old1)
        var done = false

        val written = SplitFileOperation.split(source, targetDir, 100, { _, _, bytes, total -> done = bytes == total }, { done })

        assertEquals(0, written)
        assertArrayEquals(old1, Files.readAllBytes(targetDir.resolve("$name.001")))
        assertEquals(1L, Files.list(targetDir).use { it.count() })
    }

    @Test
    fun `a file whose name is close to the length limit can be split over an older set`() {
        val targetDir = createTempDir()
        val name = "n".repeat(236) + ".bin"
        val source = Files.write(createTempDir().resolve(name), ByteArray(250) { it.toByte() })
        Files.write(targetDir.resolve("$name.001"), "old chunk one".toByteArray())

        val written = SplitFileOperation.split(source, targetDir, 100, { _, _, _, _ -> }, { false })

        assertEquals(3, written)
        assertEquals(100L, Files.size(targetDir.resolve("$name.001")))
        assertEquals(4L, Files.list(targetDir).use { it.count() })
    }

    @Test
    fun `split by parts writes the requested number of parts`() {
        for ((size, parts) in listOf(10 to 6, 100 to 30, 10_000 to 300, 7 to 7, 101 to 2)) {
            val content = ByteArray(size) { (it % 251).toByte() }
            val source = createTempFile(content)
            val out = createTempDir()

            val written = SplitFileOperation.split(source, out, 0, { _, _, _, _ -> }, { false }, parts)

            assertEquals("$size bytes into $parts", parts, written)
            val chunks = SplitFileOperation.existingChunkFiles(out, source.fileName.toString())
                .filter { !it.fileName.toString().endsWith(".crc") }
                .sortedBy { it.fileName.toString() }
            assertEquals(parts, chunks.size)
            val sizes = chunks.map { Files.size(it) }
            assertTrue("sizes $sizes", sizes.max() - sizes.min() <= 1)
            assertArrayEquals(content, chunks.flatMap { Files.readAllBytes(it).toList() }.toByteArray())
        }
    }

    @Test
    fun `split by parts refuses more parts than the file has bytes`() {
        val source = createTempFile(ByteArray(3))
        val out = createTempDir()

        assertThrows(IllegalArgumentException::class.java) {
            SplitFileOperation.split(source, out, 0, { _, _, _, _ -> }, { false }, 5)
        }
        assertTrue(Files.list(out).use { it.count() } == 0L)
    }
}
