package io.github.jhspetersson.turtlecommander.vfs

import io.github.jhspetersson.turtlecommander.service.FileOperationService
import io.github.jhspetersson.turtlecommander.service.OverwritePolicy
import io.github.jhspetersson.turtlecommander.service.OverwriteResponse
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry
import org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path
import java.util.Random
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ZipVirtualFileSystemTest {

    private lateinit var zipPath: Path
    private lateinit var vfs: ZipVirtualFileSystem

    @Before
    fun setUp() {
        zipPath = Files.createTempFile("test-archive-", ".zip")
        ZipOutputStream(Files.newOutputStream(zipPath)).use { zos ->
            zos.putNextEntry(ZipEntry("hello.txt"))
            zos.write("Hello World".toByteArray())
            zos.closeEntry()

            zos.putNextEntry(ZipEntry("subdir/"))
            zos.closeEntry()

            zos.putNextEntry(ZipEntry("subdir/nested.txt"))
            zos.write("Nested file".toByteArray())
            zos.closeEntry()
        }
        vfs = ZipVirtualFileSystem(zipPath)
    }

    @After
    fun tearDown() {
        vfs.close()
        Files.deleteIfExists(zipPath)
    }

    @Test
    fun `root is slash`() {
        assertEquals("/", vfs.root.toString())
    }

    @Test
    fun `isRoot returns true for root`() {
        assertTrue(vfs.isRoot(vfs.root))
    }

    @Test
    fun `isRoot returns false for subdir`() {
        assertFalse(vfs.isRoot(vfs.getPath("/subdir")))
    }

    @Test
    fun `getPath returns path in zip filesystem`() {
        val path = vfs.getPath("/hello.txt")
        assertEquals("/hello.txt", path.toString())
    }

    @Test
    fun `listFiles at root contains parent link`() = runBlocking {
        val entries = vfs.listFiles(vfs.root)
        val parentLink = entries.find { it.isParentLink }
        assertNotNull(parentLink)
        assertEquals("..", parentLink!!.name)
    }

    @Test
    fun `listFiles at root contains hello txt`() = runBlocking {
        val entries = vfs.listFiles(vfs.root)
        val hello = entries.find { it.name == "hello.txt" }
        assertNotNull(hello)
        assertFalse(hello!!.isDirectory)
    }

    @Test
    fun `listFiles at root contains subdir`() = runBlocking {
        val entries = vfs.listFiles(vfs.root)
        val subdir = entries.find { it.name == "subdir" }
        assertNotNull(subdir)
        assertTrue(subdir!!.isDirectory)
    }

    @Test
    fun `listFiles directories come before files`() = runBlocking {
        val entries = vfs.listFiles(vfs.root).filter { !it.isParentLink }
        val dirIndex = entries.indexOfFirst { it.isDirectory }
        val fileIndex = entries.indexOfFirst { !it.isDirectory }
        assertTrue("Directories should come before files", dirIndex < fileIndex)
    }

    @Test
    fun `listFiles in subdir contains nested file`() = runBlocking {
        val subdirPath = vfs.getPath("/subdir")
        val entries = vfs.listFiles(subdirPath)
        val nested = entries.find { it.name == "nested.txt" }
        assertNotNull(nested)
    }

    @Test
    fun `listFiles in subdir parent link points to root`() = runBlocking {
        val subdirPath = vfs.getPath("/subdir")
        val entries = vfs.listFiles(subdirPath)
        val parentLink = entries.find { it.isParentLink }
        assertNotNull(parentLink)
        assertEquals("/", parentLink!!.path.toString())
    }

    @Test
    fun `listFiles at root parent link points to archive parent`() = runBlocking {
        val entries = vfs.listFiles(vfs.root)
        val parentLink = entries.find { it.isParentLink }
        assertNotNull(parentLink)
        assertEquals(zipPath.parent, parentLink!!.path)
    }

    @Test
    fun `archivePath returns original path`() {
        assertEquals(zipPath, vfs.archivePath)
    }

    @Test
    fun `file entries have empty permissions`() = runBlocking {
        val entries = vfs.listFiles(vfs.root)
        entries.filter { !it.isParentLink }.forEach {
            assertEquals("", it.permissions)
        }
    }

    @Test
    fun `entry surfaces stored unix mode as permissions`() = runBlocking {
        val zip = Files.createTempFile("test-perm-", ".zip")
        try {
            ZipArchiveOutputStream(Files.newOutputStream(zip)).use { out ->
                val content = "data".toByteArray()
                val entry = ZipArchiveEntry("script.sh")
                entry.unixMode = 0b111_101_101 // 0755 rwxr-xr-x
                entry.size = content.size.toLong()
                out.putArchiveEntry(entry)
                out.write(content)
                out.closeArchiveEntry()
            }
            ZipVirtualFileSystem(zip).use { fs ->
                val entry = fs.listFiles(fs.root).first { it.name == "script.sh" }
                assertEquals("rwxr-xr-x", entry.permissions)
                // ZIP carries no owner/group names.
                assertEquals("", entry.owner)
                assertEquals("", entry.group)
            }
        } finally {
            Files.deleteIfExists(zip)
        }
    }

    private fun writeScriptZip(zip: java.nio.file.Path, mode: Int) {
        ZipArchiveOutputStream(Files.newOutputStream(zip)).use { out ->
            val entry = ZipArchiveEntry("script.sh")
            entry.unixMode = mode
            entry.size = 1
            out.putArchiveEntry(entry)
            out.write(byteArrayOf(1))
            out.closeArchiveEntry()
        }
    }

    @Test
    fun `a zip opened through the provider shows permissions and rereads them after a flush`() = runBlocking {
        val zip = Files.createTempFile("test-perm-provider-", ".zip")
        try {
            writeScriptZip(zip, 0b111_101_101)
            val fs = ZipFileSystemProvider().create(zip)
            try {
                assertTrue(fs is ZipVirtualFileSystem)
                assertEquals("rwxr-xr-x", fs.listFiles(fs.root).first { it.name == "script.sh" }.permissions)

                fs.close()
                writeScriptZip(zip, 0b110_100_100)
                fs.flush()

                assertEquals("rw-r--r--", fs.listFiles(fs.root).first { it.name == "script.sh" }.permissions)
            } finally {
                fs.close()
            }
        } finally {
            Files.deleteIfExists(zip)
        }
    }

    @Test
    fun `flush reopens filesystem`() = runBlocking {
        val entriesBefore = vfs.listFiles(vfs.root)
        vfs.flush()
        val entriesAfter = vfs.listFiles(vfs.root)
        assertEquals(entriesBefore.size, entriesAfter.size)
    }
}

/**
 * Exercises the fallback path used for zips that Java's built-in ZipFileSystem
 * rejects (e.g. invalid CEN headers). Even though we build valid zips here,
 * ZipExtractVirtualFileSystem can be instantiated directly. It materialises
 * lazily: opening stubs the directory tree with size-correct placeholder files,
 * and real bytes are only streamed on [VirtualFileSystem.materialize] (or any
 * repack, which must not write stub zeros into the rebuilt archive).
 */
class ZipExtractVirtualFileSystemTest {

    private lateinit var zipPath: Path
    private var vfs: ZipExtractVirtualFileSystem? = null

    @After
    fun tearDown() {
        vfs?.close()
        if (::zipPath.isInitialized) Files.deleteIfExists(zipPath)
    }

    private fun createZip(vararg entries: Pair<String, String?>) {
        zipPath = Files.createTempFile("zip-extract-test-", ".zip")
        ZipOutputStream(Files.newOutputStream(zipPath)).use { zos ->
            for ((name, content) in entries) {
                zos.putNextEntry(ZipEntry(name))
                if (content != null) zos.write(content.toByteArray())
                zos.closeEntry()
            }
        }
    }

    @Test
    fun `open stubs the tree and materialize streams real content`() = runBlocking {
        createZip(
            "a.txt" to "alpha",
            "sub/" to null,
            "sub/b.txt" to "beta",
            "sub/c.txt" to "gamma",
        )

        val extractVfs = ZipExtractVirtualFileSystem(zipPath)
        vfs = extractVfs

        val rootEntries = extractVfs.listFiles(extractVfs.root).filter { !it.isParentLink }
        assertNotNull(rootEntries.find { it.name == "a.txt" })
        assertNotNull(rootEntries.find { it.name == "sub" })

        val subEntries = extractVfs.listFiles(extractVfs.getPath("/sub")).filter { !it.isParentLink }
        assertNotNull(subEntries.find { it.name == "b.txt" })
        assertNotNull(subEntries.find { it.name == "c.txt" })

        // Lazy contract: before materialization the stub has the right size but no content.
        val aPath = extractVfs.getPath("/a.txt")
        assertEquals("alpha".length.toLong(), Files.size(aPath))
        assertNotEquals("alpha", Files.readString(aPath))

        // After materialization the real bytes are in place (and a second call is a no-op).
        extractVfs.materialize(aPath)
        assertEquals("alpha", Files.readString(aPath))
        extractVfs.materialize(aPath)
        assertEquals("alpha", Files.readString(aPath))

        val bPath = extractVfs.getPath("/sub/b.txt")
        extractVfs.materialize(bPath)
        assertEquals("beta", Files.readString(bPath))
    }

    @Test
    fun `registry dispatch materializes through OpenVfsRegistry`() = runBlocking {
        createZip("payload.txt" to "registry-routed")
        val extractVfs = ZipExtractVirtualFileSystem(zipPath)
        vfs = extractVfs

        val path = extractVfs.getPath("/payload.txt")
        OpenVfsRegistry.materializeIfNeeded(path)
        assertEquals("registry-routed", Files.readString(path))
    }

    @Test
    fun `repack materializes pending stubs instead of writing zeros`() = runBlocking {
        createZip(
            "kept.txt" to "kept-content",
            "renamed.txt" to "renamed-content",
        )
        val extractVfs = ZipExtractVirtualFileSystem(zipPath)
        vfs = extractVfs

        // renameFile triggers a repack while both entries are still unmaterialized stubs.
        extractVfs.renameFile(extractVfs.getPath("/renamed.txt"), "after.txt")

        // Read the rewritten archive with a completely fresh VFS: every entry must carry
        // its real bytes — a zero-filled stub leaking into the repack would show up here.
        extractVfs.close()
        vfs = null
        val reopened = ZipExtractVirtualFileSystem(zipPath)
        vfs = reopened
        val kept = reopened.getPath("/kept.txt")
        reopened.materialize(kept)
        assertEquals("kept-content", Files.readString(kept))
        val renamed = reopened.getPath("/after.txt")
        reopened.materialize(renamed)
        assertEquals("renamed-content", Files.readString(renamed))
    }

    @Test
    fun `materialize then flush does not rewrite the archive`() = runBlocking {
        createZip("read-only-use.txt" to "just reading")
        val extractVfs = ZipExtractVirtualFileSystem(zipPath)
        vfs = extractVfs

        val bytesBefore = Files.readAllBytes(zipPath)
        extractVfs.materialize(extractVfs.getPath("/read-only-use.txt"))
        extractVfs.flush()

        assertArrayEquals(
            "copying a file out (materialize + flush) must leave the archive byte-identical",
            bytesBefore,
            Files.readAllBytes(zipPath),
        )
    }

    @Test
    fun `overwriting a pending stub survives the repack`() = runBlocking {
        createZip("o.txt" to "original")
        val extractVfs = ZipExtractVirtualFileSystem(zipPath)
        vfs = extractVfs

        // Simulates copy-into-archive replacing an existing, still-unmaterialized entry.
        Files.writeString(extractVfs.getPath("/o.txt"), "user-overwrite")
        extractVfs.flush()

        extractVfs.close()
        vfs = null
        val reopened = ZipExtractVirtualFileSystem(zipPath)
        vfs = reopened
        val p = reopened.getPath("/o.txt")
        reopened.materialize(p)
        assertEquals("the user's bytes must win over the original entry", "user-overwrite", Files.readString(p))
    }

    @Test
    fun `deleting a pending stub is not resurrected by the repack`() = runBlocking {
        createZip("del.txt" to "doomed", "keep.txt" to "kept")
        val extractVfs = ZipExtractVirtualFileSystem(zipPath)
        vfs = extractVfs

        Files.delete(extractVfs.getPath("/del.txt"))
        extractVfs.flush()

        extractVfs.close()
        vfs = null
        val reopened = ZipExtractVirtualFileSystem(zipPath)
        vfs = reopened
        assertFalse("deleted entry must not come back", Files.exists(reopened.getPath("/del.txt")))
        val keep = reopened.getPath("/keep.txt")
        reopened.materialize(keep)
        assertEquals("kept", Files.readString(keep))
    }

    @Test
    fun `entries are still materializable after a clean flush`() = runBlocking {
        // A clean flush with an unchanged archive keeps the temp dir (and the open
        // reader) as is — pending stubs must remain materializable afterwards.
        createZip("f.txt" to "flush-me")
        val extractVfs = ZipExtractVirtualFileSystem(zipPath)
        vfs = extractVfs

        extractVfs.flush()

        val path = extractVfs.getPath("/f.txt")
        extractVfs.materialize(path)
        assertEquals("flush-me", Files.readString(path))
    }

    @Test
    fun `moving an unmaterialized entry out of the archive carries real bytes`() = runBlocking {
        // Lazy-VFS temp dirs live on the default filesystem, so a move out of the archive
        // takes the same-filesystem Files.move fast path — which must materialize first
        // instead of relocating the zero-filled stub.
        createZip("move-me.txt" to "real bytes")
        val extractVfs = ZipExtractVirtualFileSystem(zipPath)
        vfs = extractVfs

        val destDir = Files.createTempDirectory("zip-extract-move-out-")
        try {
            val service = FileOperationService(CoroutineScope(Dispatchers.Unconfined))
            service.moveFilesWithProgress(
                sources = listOf(extractVfs.getPath("/move-me.txt")),
                destination = destDir,
                initialPolicy = OverwritePolicy.OVERWRITE_ALL,
                onProgress = { _, _ -> },
                onOverwriteConfirm = { OverwriteResponse.OVERWRITE_ALL },
                onError = { _, e -> fail("Unexpected error: $e") },
                isCancelled = { false },
            )
            assertEquals("real bytes", Files.readString(destDir.resolve("move-me.txt")))
        } finally {
            destDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `handles empty archive`() = runBlocking {
        createZip()
        val extractVfs = ZipExtractVirtualFileSystem(zipPath)
        vfs = extractVfs
        val entries = extractVfs.listFiles(extractVfs.root).filter { !it.isParentLink }
        assertTrue(entries.isEmpty())
    }

    @Test
    fun `extract strategy repack keeps recorded unix mode of untouched entries`() = runBlocking {
        val zip = Files.createTempFile("zip-modes-", ".zip")
        try {
            ZipArchiveOutputStream(Files.newOutputStream(zip)).use { out ->
                for ((name, mode) in listOf("script.sh" to 0b111_101_101, "data.txt" to 0b110_100_100)) {
                    val content = "payload".toByteArray()
                    val entry = ZipArchiveEntry(name)
                    entry.unixMode = mode
                    entry.size = content.size.toLong()
                    out.putArchiveEntry(entry)
                    out.write(content)
                    out.closeArchiveEntry()
                }
            }
            ZipExtractVirtualFileSystem(zip).use { fs ->
                fs.renameFile(fs.getPath("/data.txt"), "renamed.txt")
            }
            org.apache.commons.compress.archivers.zip.ZipFile.builder().setPath(zip).get().use { zf ->
                assertEquals(0b111_101_101, zf.getEntry("script.sh").unixMode)
                assertEquals(0b110_100_100, zf.getEntry("renamed.txt").unixMode)
            }
        } finally {
            Files.deleteIfExists(zip)
        }
    }

    @Test
    fun `truncated zip aborts the repack instead of dropping its entries`() {
        zipPath = Files.createTempFile("zip-extract-test-", ".zip")
        val payload = ByteArray(64 * 1024).also { Random(7).nextBytes(it) }
        ZipOutputStream(Files.newOutputStream(zipPath)).use { zos ->
            zos.putNextEntry(ZipEntry("blob.bin"))
            zos.write(payload)
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("renamed.txt"))
            zos.write("small".toByteArray())
            zos.closeEntry()
        }
        val extractVfs = ZipExtractVirtualFileSystem(zipPath)
        vfs = extractVfs
        extractVfs.materialize(extractVfs.getPath("/renamed.txt"))
        val truncated = Files.readAllBytes(zipPath).copyOf(8 * 1024)
        Files.write(zipPath, truncated)

        val thrown = runCatching {
            runBlocking { extractVfs.renameFile(extractVfs.getPath("/renamed.txt"), "after.txt") }
        }.exceptionOrNull()

        assertNotNull("a materialisation failure must abort the repack", thrown)
        assertTrue("message must name the entry: ${thrown!!.message}", thrown.message!!.contains("blob.bin"))
        assertArrayEquals("the archive must not be rewritten", truncated, Files.readAllBytes(zipPath))
        assertTrue("the stub must survive the failed repack", Files.exists(extractVfs.getPath("/blob.bin")))
        assertEquals("small", Files.readString(extractVfs.getPath("/after.txt")))
    }

    @Test
    fun `entry that cannot be extracted makes the archive read-only instead of vanishing on repack`() {
        createZip("a" to "file", "a/b" to "shadowed")
        val extractVfs = ZipExtractVirtualFileSystem(zipPath)
        vfs = extractVfs
        val original = Files.readAllBytes(zipPath)

        assertEquals(listOf("a/b"), extractVfs.unextractableEntries)
        assertTrue(extractVfs.isReadOnly)
        val renameFailure = runCatching { runBlocking { extractVfs.renameFile(extractVfs.getPath("/a"), "c") } }.exceptionOrNull()
        assertTrue("rename must be refused: $renameFailure", renameFailure is UnsupportedOperationException)
        Files.writeString(extractVfs.getPath("/a"), "edited")
        extractVfs.flush()
        assertArrayEquals("a read-only archive must never be repacked", original, Files.readAllBytes(zipPath))
    }

    private fun createLegacyNameZip(vararg entries: Pair<String, String>, utf8Flagged: Set<String> = emptySet()) {
        zipPath = Files.createTempFile("zip-legacy-names-", ".zip")
        ZipArchiveOutputStream(Files.newOutputStream(zipPath)).use { zip ->
            zip.setEncoding(ZipNameCharset.fallback().name())
            zip.setUseLanguageEncodingFlag(true)
            zip.setFallbackToUTF8(true)
            for ((name, content) in entries) {
                val entry = ZipArchiveEntry(name)
                if (name in utf8Flagged) entry.generalPurposeBit.useUTF8ForNames(true)
                zip.putArchiveEntry(entry)
                zip.write(content.toByteArray())
                zip.closeArchiveEntry()
            }
        }
    }

    private fun persistedEntries(charset: java.nio.charset.Charset): List<Triple<String, ByteArray, Boolean>> =
        org.apache.commons.compress.archivers.zip.ZipFile.builder().setPath(zipPath).setCharset(charset).get().use { zip ->
            val result = mutableListOf<Triple<String, ByteArray, Boolean>>()
            val entries = zip.entries
            while (entries.hasMoreElements()) {
                val entry = entries.nextElement()
                result.add(Triple(entry.name, entry.rawName, entry.generalPurposeBit.usesUTF8ForNames()))
            }
            result.sortedBy { it.first }
        }

    @Test
    fun `names in a legacy charset are decoded instead of collapsing to question marks`() = runBlocking {
        createLegacyNameZip("café.txt" to "acute", "cafè.txt" to "grave", "plain.txt" to "plain")
        val extractVfs = ZipExtractVirtualFileSystem(zipPath)
        vfs = extractVfs

        val names = extractVfs.listFiles(extractVfs.root).filter { !it.isParentLink }.map { it.name }.sorted()
        assertEquals(listOf("cafè.txt", "café.txt", "plain.txt"), names)
        val acute = extractVfs.getPath("/café.txt")
        val grave = extractVfs.getPath("/cafè.txt")
        extractVfs.materializeAll(listOf(acute, grave))
        assertEquals("acute", Files.readString(acute))
        assertEquals("grave", Files.readString(grave))
        assertFalse(extractVfs.isReadOnly)
        assertTrue(extractVfs.unextractableEntries.isEmpty())
    }

    @Test
    fun `utf-8 flagged entries keep their names next to legacy ones`() = runBlocking {
        createLegacyNameZip("café.txt" to "acute", "日本.txt" to "nihon", utf8Flagged = setOf("日本.txt"))
        val extractVfs = ZipExtractVirtualFileSystem(zipPath)
        vfs = extractVfs

        val names = extractVfs.listFiles(extractVfs.root).filter { !it.isParentLink }.map { it.name }.sorted()
        assertEquals(listOf("café.txt", "日本.txt"), names)
    }

    @Test
    fun `repack writes legacy names back with their original bytes and new names as utf-8`() = runBlocking {
        createLegacyNameZip("café.txt" to "acute", "plain.txt" to "plain")
        val fallback = ZipNameCharset.fallback()
        val originalRaw = "café.txt".toByteArray(fallback)
        val extractVfs = ZipExtractVirtualFileSystem(zipPath)
        vfs = extractVfs

        Files.writeString(extractVfs.getPath("/plain.txt"), "edited")
        Files.writeString(extractVfs.getPath("/日本.txt"), "nihon")
        extractVfs.flush()

        val persisted = persistedEntries(fallback)
        assertEquals(listOf("café.txt", "plain.txt", "日本.txt"), persisted.map { it.first })
        val legacy = persisted.first { it.first == "café.txt" }
        assertArrayEquals(originalRaw, legacy.second)
        assertFalse(legacy.third)
        val added = persisted.first { it.first == "日本.txt" }
        assertTrue(added.third)
        assertArrayEquals("日本.txt".toByteArray(Charsets.UTF_8), added.second)
        val reopened = listOf(extractVfs.getPath("/café.txt"), extractVfs.getPath("/plain.txt"))
        extractVfs.materializeAll(reopened)
        assertEquals("acute", Files.readString(reopened[0]))
        assertEquals("edited", Files.readString(reopened[1]))
    }
}
