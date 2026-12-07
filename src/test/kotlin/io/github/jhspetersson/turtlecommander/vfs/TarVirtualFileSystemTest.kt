package io.github.jhspetersson.turtlecommander.vfs

import kotlinx.coroutines.runBlocking
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.util.Date

class TarVirtualFileSystemTest {

    private lateinit var tarPath: Path
    private lateinit var vfs: TarVirtualFileSystem

    @Before
    fun setUp() {
        tarPath = Files.createTempFile("test-archive-", ".tar")
        TarArchiveOutputStream(Files.newOutputStream(tarPath)).use { tar ->
            val dirEntry = TarArchiveEntry("mydir/")
            tar.putArchiveEntry(dirEntry)
            tar.closeArchiveEntry()

            val content = "Hello from tar".toByteArray()
            val fileEntry = TarArchiveEntry("mydir/hello.txt")
            fileEntry.size = content.size.toLong()
            tar.putArchiveEntry(fileEntry)
            tar.write(content)
            tar.closeArchiveEntry()

            val rootContent = "Root file".toByteArray()
            val rootFile = TarArchiveEntry("root.txt")
            rootFile.size = rootContent.size.toLong()
            tar.putArchiveEntry(rootFile)
            tar.write(rootContent)
            tar.closeArchiveEntry()
        }
        vfs = TarVirtualFileSystem(tarPath, inputStreamFactory = { Files.newInputStream(it) }, outputStreamFactory = { Files.newOutputStream(it) })
    }

    @After
    fun tearDown() {
        vfs.close()
        Files.deleteIfExists(tarPath)
    }

    @Test
    fun `root is temp directory`() {
        assertTrue(Files.isDirectory(vfs.root))
    }

    @Test
    fun `entry surfaces tar mode owner and group as permissions`() = runBlocking {
        val tar = Files.createTempFile("test-perm-", ".tar")
        try {
            TarArchiveOutputStream(Files.newOutputStream(tar)).use { out ->
                val content = "data".toByteArray()
                val entry = TarArchiveEntry("script.sh")
                entry.mode = 0b111_101_101 // 0755 rwxr-xr-x
                entry.userName = "alice"
                entry.groupName = "devs"
                entry.size = content.size.toLong()
                out.putArchiveEntry(entry)
                out.write(content)
                out.closeArchiveEntry()
            }
            TarVirtualFileSystem(tar, inputStreamFactory = { Files.newInputStream(it) }).use { fs ->
                val entry = fs.listFiles(fs.root).first { it.name == "script.sh" }
                assertEquals("rwxr-xr-x", entry.permissions)
                assertEquals("alice", entry.owner)
                assertEquals("devs", entry.group)
            }
        } finally {
            Files.deleteIfExists(tar)
        }
    }

    @Test
    fun `isRoot returns true for root`() {
        assertTrue(vfs.isRoot(vfs.root))
    }

    @Test
    fun `isRoot returns false for subpath`() {
        assertFalse(vfs.isRoot(vfs.root.resolve("mydir")))
    }

    @Test
    fun `getPath with empty string returns root`() {
        assertEquals(vfs.root, vfs.getPath(""))
    }

    @Test
    fun `getPath with slash returns root`() {
        assertEquals(vfs.root, vfs.getPath("/"))
    }

    @Test
    fun `getPath resolves relative path`() {
        val path = vfs.getPath("mydir")
        assertEquals(vfs.root.resolve("mydir"), path)
    }

    @Test
    fun `getPath strips leading slash`() {
        val path = vfs.getPath("/mydir")
        assertEquals(vfs.root.resolve("mydir"), path)
    }

    @Test
    fun `listFiles at root has parent link`() = runBlocking {
        val entries = vfs.listFiles(vfs.root)
        val parent = entries.find { it.isParentLink }
        assertNotNull(parent)
        assertEquals("..", parent!!.name)
    }

    @Test
    fun `listFiles at root contains directory`() = runBlocking {
        val entries = vfs.listFiles(vfs.root)
        val dir = entries.find { it.name == "mydir" }
        assertNotNull(dir)
        assertTrue(dir!!.isDirectory)
    }

    @Test
    fun `listFiles at root contains file`() = runBlocking {
        val entries = vfs.listFiles(vfs.root)
        val file = entries.find { it.name == "root.txt" }
        assertNotNull(file)
        assertFalse(file!!.isDirectory)
    }

    @Test
    fun `listFiles directories sorted before files`() = runBlocking {
        val entries = vfs.listFiles(vfs.root).filter { !it.isParentLink }
        val dirIdx = entries.indexOfFirst { it.isDirectory }
        val fileIdx = entries.indexOfFirst { !it.isDirectory }
        assertTrue(dirIdx < fileIdx)
    }

    @Test
    fun `listFiles in subdir contains nested file`() = runBlocking {
        val entries = vfs.listFiles(vfs.root.resolve("mydir"))
        val file = entries.find { it.name == "hello.txt" }
        assertNotNull(file)
        assertEquals("Hello from tar".length.toLong(), file!!.size)
    }

    @Test
    fun `listFiles subdir parent link points to root`() = runBlocking {
        val entries = vfs.listFiles(vfs.root.resolve("mydir"))
        val parent = entries.find { it.isParentLink }
        assertNotNull(parent)
        assertEquals(vfs.root, parent!!.path)
    }

    @Test
    fun `archivePath returns original path`() {
        assertEquals(tarPath, vfs.archivePath)
    }

    @Test
    fun `close cleans up temp directory`() {
        val tempDir = vfs.root
        assertTrue(Files.exists(tempDir))
        vfs.close()
        assertFalse(Files.exists(tempDir))
    }

    @Test
    fun `entries are lazy stubs until materialized`() = runBlocking {
        val hello = vfs.root.resolve("mydir/hello.txt")
        // Lazy contract: right size, no content until materialized; idempotent afterwards.
        assertEquals("Hello from tar".length.toLong(), Files.size(hello))
        assertNotEquals("Hello from tar", Files.readString(hello))
        vfs.materialize(hello)
        assertEquals("Hello from tar", Files.readString(hello))
        vfs.materialize(hello)
        assertEquals("Hello from tar", Files.readString(hello))
    }

    @Test
    fun `materializeAll fills every stub in a single pass`() = runBlocking {
        var opens = 0
        val counting = TarVirtualFileSystem(
            tarPath,
            inputStreamFactory = { opens++; Files.newInputStream(it) },
            outputStreamFactory = { Files.newOutputStream(it) },
        )
        counting.use { vfs ->
            val hello = vfs.root.resolve("mydir/hello.txt")
            val root = vfs.root.resolve("root.txt")
            assertEquals(1, opens)

            vfs.materializeAll(listOf(hello, root, vfs.root.resolve("mydir")))
            assertEquals(2, opens)
            assertEquals("Hello from tar", Files.readString(hello))
            assertEquals("Root file", Files.readString(root))

            vfs.materializeAll(listOf(hello, root))
            vfs.materialize(hello)
            assertEquals(2, opens)
        }
    }

    @Test
    fun `rename repacks the original bytes, not the stub`() = runBlocking {
        // renameFile moves the stub and repacks while everything is still pending — the
        // repacked archive must carry the real bytes for both the renamed entry and its
        // untouched siblings.
        vfs.renameFile(vfs.root.resolve("root.txt"), "renamed.txt")
        vfs.close()

        vfs = TarVirtualFileSystem(
            tarPath,
            inputStreamFactory = { Files.newInputStream(it) },
            outputStreamFactory = { Files.newOutputStream(it) },
        )
        val renamed = vfs.root.resolve("renamed.txt")
        vfs.materialize(renamed)
        assertEquals("Root file", Files.readString(renamed))
        val hello = vfs.root.resolve("mydir/hello.txt")
        vfs.materialize(hello)
        assertEquals("Hello from tar", Files.readString(hello))
    }

    @Test
    fun `renaming a directory repacks the real bytes of its lazy children`() = runBlocking {
        vfs.renameFile(vfs.root.resolve("mydir"), "renamed")
        vfs.close()

        vfs = TarVirtualFileSystem(
            tarPath,
            inputStreamFactory = { Files.newInputStream(it) },
            outputStreamFactory = { Files.newOutputStream(it) },
        )
        val hello = vfs.root.resolve("renamed/hello.txt")
        vfs.materialize(hello)
        assertEquals("Hello from tar", Files.readString(hello))
        val root = vfs.root.resolve("root.txt")
        vfs.materialize(root)
        assertEquals("Root file", Files.readString(root))
    }

    @Test
    fun `case-only rename keeps the entry under its new spelling`() = runBlocking {
        vfs.materialize(vfs.root.resolve("root.txt"))
        vfs.renameFile(vfs.root.resolve("root.txt"), "ROOT.txt")

        val names = Files.list(vfs.root).use { stream -> stream.map { it.fileName.toString() }.toList() }
        assertTrue(names.toString(), "ROOT.txt" in names)
        assertFalse(names.toString(), "root.txt" in names)
        vfs.close()

        val reopened = TarVirtualFileSystem(
            tarPath,
            inputStreamFactory = { Files.newInputStream(it) },
            outputStreamFactory = { Files.newOutputStream(it) },
        )
        reopened.use { fresh ->
            val entries = fresh.listFiles(fresh.root).filter { !it.isParentLink }.map { it.name }
            assertTrue(entries.toString(), "ROOT.txt" in entries)
            val renamed = fresh.root.resolve("ROOT.txt")
            fresh.materialize(renamed)
            assertEquals("Root file", Files.readString(renamed))
        }
        vfs = TarVirtualFileSystem(tarPath, inputStreamFactory = { Files.newInputStream(it) }, outputStreamFactory = { Files.newOutputStream(it) })
    }

    @Test
    fun `dangling symlink entry does not prevent opening the archive`() = runBlocking {
        vfs.close()
        val withLink = Files.createTempFile("test-dangling-link-", ".tar")
        try {
            TarArchiveOutputStream(Files.newOutputStream(withLink)).use { tar ->
                val content = "regular".toByteArray()
                val fileEntry = TarArchiveEntry("regular.txt")
                fileEntry.size = content.size.toLong()
                tar.putArchiveEntry(fileEntry)
                tar.write(content)
                tar.closeArchiveEntry()

                val linkEntry = TarArchiveEntry("dangling", TarArchiveEntry.LF_SYMLINK)
                linkEntry.linkName = "nowhere.txt"
                tar.putArchiveEntry(linkEntry)
                tar.closeArchiveEntry()
            }

            val opened = TarVirtualFileSystem(
                withLink,
                inputStreamFactory = { Files.newInputStream(it) },
                outputStreamFactory = { Files.newOutputStream(it) },
            )
            opened.use { fs ->
                val names = fs.listFiles(fs.root).filter { !it.isParentLink }.map { it.name }
                assertTrue(names.toString(), "regular.txt" in names)
                if (Files.isSymbolicLink(fs.root.resolve("dangling"))) {
                    assertTrue(names.toString(), "dangling" in names)
                }
            }
        } finally {
            Files.deleteIfExists(withLink)
            vfs = TarVirtualFileSystem(tarPath, inputStreamFactory = { Files.newInputStream(it) }, outputStreamFactory = { Files.newOutputStream(it) })
        }
    }

    @Test
    fun `hard link entries resolve to real content at open`() = runBlocking {
        val linkTar = Files.createTempFile("tar-hardlink-", ".tar")
        try {
            TarArchiveOutputStream(Files.newOutputStream(linkTar)).use { tar ->
                val content = "shared bytes".toByteArray()
                val target = TarArchiveEntry("target.txt")
                target.size = content.size.toLong()
                tar.putArchiveEntry(target)
                tar.write(content)
                tar.closeArchiveEntry()
                val link = TarArchiveEntry("link.txt", TarArchiveEntry.LF_LINK)
                link.linkName = "target.txt"
                tar.putArchiveEntry(link)
                tar.closeArchiveEntry()
            }
            val linkVfs = TarVirtualFileSystem(
                linkTar,
                inputStreamFactory = { Files.newInputStream(it) },
                outputStreamFactory = { Files.newOutputStream(it) },
            )
            linkVfs.use {
                // Hard links must carry real bytes immediately, with no materialize call:
                // a link created against a stub inode would keep pointing at the zeros
                // after the target's atomic replacement.
                assertEquals("shared bytes", Files.readString(it.root.resolve("link.txt")))
                assertEquals("shared bytes", Files.readString(it.root.resolve("target.txt")))
            }
        } finally {
            Files.deleteIfExists(linkTar)
        }
    }

    @Test
    fun `hard links are resolved in a single extra pass`() = runBlocking {
        val linkTar = Files.createTempFile("tar-hardlinks-", ".tar")
        try {
            TarArchiveOutputStream(Files.newOutputStream(linkTar)).use { tar ->
                for (i in 0 until 5) {
                    val content = "bytes $i".toByteArray()
                    val target = TarArchiveEntry("t$i.txt")
                    target.size = content.size.toLong()
                    tar.putArchiveEntry(target)
                    tar.write(content)
                    tar.closeArchiveEntry()
                    val link = TarArchiveEntry("l$i.txt", TarArchiveEntry.LF_LINK)
                    link.linkName = "t$i.txt"
                    tar.putArchiveEntry(link)
                    tar.closeArchiveEntry()
                }
            }
            var opens = 0
            TarVirtualFileSystem(
                linkTar,
                inputStreamFactory = { opens++; Files.newInputStream(it) },
                outputStreamFactory = { Files.newOutputStream(it) },
            ).use { fs ->
                assertEquals(2, opens)
                for (i in 0 until 5) {
                    assertEquals("bytes $i", Files.readString(fs.root.resolve("l$i.txt")))
                    assertEquals("bytes $i", Files.readString(fs.root.resolve("t$i.txt")))
                }
            }
        } finally {
            Files.deleteIfExists(linkTar)
        }
    }

    @Test
    fun `flush keeps the temp dir when nothing changed and re-extracts when the archive did`() = runBlocking {
        val oldRoot = vfs.root

        // Clean flush + unchanged archive: the existing temp dir is kept as is.
        vfs.flush()
        assertEquals("clean flush must not re-extract", oldRoot, vfs.root)
        assertTrue(Files.exists(oldRoot))

        // Simulate an external rewrite of the archive (new mtime): flush must re-extract.
        Files.setLastModifiedTime(
            tarPath,
            java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis() + 5_000),
        )
        vfs.flush()
        val newRoot = vfs.root
        assertNotEquals("changed archive must trigger a re-extract", oldRoot, newRoot)
        // Old root should be cleaned up
        assertFalse(Files.exists(oldRoot))
        // New root should exist
        assertTrue(Files.exists(newRoot))
    }

    /**
     * Regression: when a tar contains a symlink and the host filesystem cannot create one
     * (e.g. Windows without SeCreateSymbolicLinkPrivilege), repack must still re-emit the
     * symlink entry so round-tripping doesn't silently strip it.
     */
    @Test
    fun `symlink preserved on repack when local symlink creation fails`() = runBlocking {
        // Close the default vfs from setUp; we rebuild from scratch with a symlink entry.
        vfs.close()

        val withSymlink = Files.createTempFile("test-symlink-archive-", ".tar")
        try {
            TarArchiveOutputStream(Files.newOutputStream(withSymlink)).use { tar ->
                tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX)
                tar.setBigNumberMode(TarArchiveOutputStream.BIGNUMBER_POSIX)

                val content = "regular".toByteArray()
                val fileEntry = TarArchiveEntry("regular.txt")
                fileEntry.size = content.size.toLong()
                tar.putArchiveEntry(fileEntry)
                tar.write(content)
                tar.closeArchiveEntry()

                val linkEntry = TarArchiveEntry("link-to-regular", TarArchiveEntry.LF_SYMLINK)
                linkEntry.linkName = "regular.txt"
                tar.putArchiveEntry(linkEntry)
                tar.closeArchiveEntry()
            }

            // Inject an extraction that skips actual symlink creation regardless of host OS —
            // mirrors the failure path taken on Windows without privileges.
            val innerFs = TarVirtualFileSystem(
                withSymlink,
                inputStreamFactory = { Files.newInputStream(it) },
                outputStreamFactory = { Files.newOutputStream(it) },
            )
            innerFs.use { innerFs ->
                // Force the "failed to materialize symlink" code path by clearing any that did
                // succeed, and re-injecting via the extract side effect. On Linux/macOS the
                // symlink *will* have been created; rename still works. We directly verify the
                // repack's unresolved-symlink fallback by removing the file and re-renaming.
                val link = innerFs.root.resolve("link-to-regular")
                if (Files.isSymbolicLink(link)) {
                    Files.delete(link)
                    // Mark as unresolved using the internal map so repack re-emits it.
                    innerFs.markUnresolvedSymlinkForTest("link-to-regular", "regular.txt")
                }

                // Rename the regular file to trigger a repack.
                innerFs.renameFile(innerFs.root.resolve("regular.txt"), "renamed.txt")
            }

            // Re-read the archive and assert the symlink entry is present with the original target.
            val entries = mutableListOf<Pair<String, String?>>()
            Files.newInputStream(withSymlink).use { raw ->
                TarArchiveInputStream(raw).use { tar ->
                    var entry = tar.nextEntry
                    while (entry != null) {
                        entries.add(entry.name to if (entry.isSymbolicLink) entry.linkName else null)
                        entry = tar.nextEntry
                    }
                }
            }
            val symlinkEntry = entries.find { it.first == "link-to-regular" }
            assertNotNull("symlink must survive repack", symlinkEntry)
            assertEquals("regular.txt", symlinkEntry!!.second)
            assertTrue("renamed file must be present", entries.any { it.first == "renamed.txt" })
        } finally {
            Files.deleteIfExists(withSymlink)
            // Re-create the original vfs so tearDown can close it safely.
            vfs = TarVirtualFileSystem(
                tarPath,
                inputStreamFactory = { Files.newInputStream(it) },
                outputStreamFactory = { Files.newOutputStream(it) },
            )
        }
    }

    @Test
    fun `symlink-then-child entry cannot write outside the extraction root`() {
        val outsideDir = Files.createTempDirectory("tar-escape-outside-")
        val malicious = Files.createTempFile("tar-escape-", ".tar")
        try {
            TarArchiveOutputStream(Files.newOutputStream(malicious)).use { tar ->
                // The linkname embeds an absolute temp path, whose length depends on the host
                // (macOS TMPDIR alone is ~50 chars) — without POSIX long-name support the
                // classic header's 100-byte linkname field makes putArchiveEntry throw.
                tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX)
                // A symlink pointing at an absolute path outside the temp dir...
                val link = TarArchiveEntry("escape", TarArchiveEntry.LF_SYMLINK)
                link.linkName = outsideDir.toString()
                tar.putArchiveEntry(link)
                tar.closeArchiveEntry()

                // ...followed by a child entry that would be written *through* the symlink.
                val content = "pwned".toByteArray()
                val child = TarArchiveEntry("escape/pwned.txt")
                child.size = content.size.toLong()
                tar.putArchiveEntry(child)
                tar.write(content)
                tar.closeArchiveEntry()
            }

            TarVirtualFileSystem(
                malicious,
                inputStreamFactory = { Files.newInputStream(it) },
                outputStreamFactory = { Files.newOutputStream(it) },
            ).use { fs ->
                assertFalse(
                    "nothing must be written outside the extraction root via the symlink",
                    Files.exists(outsideDir.resolve("pwned.txt")),
                )
                // The child is instead contained: "escape" became a real directory in the temp dir.
                assertTrue(
                    "child entry must be contained inside the extraction root",
                    Files.exists(fs.root.resolve("escape").resolve("pwned.txt")),
                )
            }
        } finally {
            Files.deleteIfExists(outsideDir.resolve("pwned.txt"))
            Files.deleteIfExists(outsideDir)
            Files.deleteIfExists(malicious)
        }
    }

    @Test
    fun `hard link to a host file outside the archive is refused`() {
        val outsideDir = Files.createTempDirectory("tar-hardlink-outside-")
        val secret = outsideDir.resolve("secret.txt")
        Files.writeString(secret, "top secret")
        val malicious = Files.createTempFile("tar-hardlink-", ".tar")
        try {
            TarArchiveOutputStream(Files.newOutputStream(malicious)).use { tar ->
                // See the symlink test above: the absolute-path linkname can exceed the
                // classic header's 100-byte field on hosts with a long temp dir.
                tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX)
                val link = TarArchiveEntry("stolen.txt", TarArchiveEntry.LF_LINK)
                link.linkName = secret.toString() // absolute path outside the archive
                tar.putArchiveEntry(link)
                tar.closeArchiveEntry()
            }

            TarVirtualFileSystem(
                malicious,
                inputStreamFactory = { Files.newInputStream(it) },
                outputStreamFactory = { Files.newOutputStream(it) },
            ).use { fs ->
                assertFalse(
                    "a hard link escaping the archive root must not pull the host file in",
                    Files.exists(fs.root.resolve("stolen.txt")),
                )
            }
        } finally {
            Files.deleteIfExists(secret)
            Files.deleteIfExists(outsideDir)
            Files.deleteIfExists(malicious)
        }
    }

    @Test
    fun `repack keeps recorded mode owner and group of untouched entries`() = runBlocking {
        val tar = Files.createTempFile("tar-modes-", ".tar")
        try {
            TarArchiveOutputStream(Files.newOutputStream(tar)).use { out ->
                for ((name, mode) in listOf("script.sh" to 0b111_101_101, "data.txt" to 0b110_100_100)) {
                    val content = "payload".toByteArray()
                    val entry = TarArchiveEntry(name)
                    entry.mode = mode
                    entry.userName = "alice"
                    entry.groupName = "devs"
                    entry.userId = 1000
                    entry.groupId = 2000
                    entry.size = content.size.toLong()
                    out.putArchiveEntry(entry)
                    out.write(content)
                    out.closeArchiveEntry()
                }
            }
            TarVirtualFileSystem(
                tar,
                inputStreamFactory = { Files.newInputStream(it) },
                outputStreamFactory = { Files.newOutputStream(it) },
            ).use { fs ->
                fs.renameFile(fs.root.resolve("data.txt"), "renamed.txt")
            }
            val entries = mutableMapOf<String, TarArchiveEntry>()
            TarArchiveInputStream(Files.newInputStream(tar)).use { input ->
                var entry = input.nextEntry
                while (entry != null) {
                    entries[entry.name] = entry
                    entry = input.nextEntry
                }
            }
            val script = entries.getValue("script.sh")
            assertEquals(0b111_101_101, script.mode)
            assertEquals("alice", script.userName)
            assertEquals("devs", script.groupName)
            assertEquals(1000L, script.longUserId)
            assertEquals(2000L, script.longGroupId)
            val renamed = entries.getValue("renamed.txt")
            assertEquals(0b110_100_100, renamed.mode)
            assertEquals("alice", renamed.userName)
        } finally {
            Files.deleteIfExists(tar)
        }
    }

    @Test
    fun `symlink mtime is written to the link itself, not to a lazy target stub`() = runBlocking {
        val linkTar = Files.createTempFile("tar-symlink-mtime-", ".tar")
        try {
            TarArchiveOutputStream(Files.newOutputStream(linkTar)).use { tar ->
                val content = "real bytes".toByteArray()
                val target = TarArchiveEntry("target.txt")
                target.size = content.size.toLong()
                target.modTime = Date(1_600_000_000_000L)
                tar.putArchiveEntry(target)
                tar.write(content)
                tar.closeArchiveEntry()
                val link = TarArchiveEntry("link.txt", TarArchiveEntry.LF_SYMLINK)
                link.linkName = "target.txt"
                link.modTime = Date(1_700_000_000_000L)
                tar.putArchiveEntry(link)
                tar.closeArchiveEntry()
            }
            val linkVfs = TarVirtualFileSystem(
                linkTar,
                inputStreamFactory = { Files.newInputStream(it) },
                outputStreamFactory = { Files.newOutputStream(it) },
            )
            linkVfs.use {
                val linkPath = it.root.resolve("link.txt")
                val targetPath = it.root.resolve("target.txt")
                assumeTrue("symbolic link creation not permitted on this host", Files.isSymbolicLink(linkPath))
                assertEquals(FileTime.fromMillis(1_600_000_000_000L), Files.getLastModifiedTime(targetPath))
                it.materialize(targetPath)
                assertEquals("real bytes", Files.readString(targetPath))
            }
        } finally {
            Files.deleteIfExists(linkTar)
        }
    }

    @Test
    fun `symlink chain through an in-tree link cannot escape the extraction root`() {
        val marker = "turtle-zipslip-${java.util.UUID.randomUUID()}.txt"
        val malicious = Files.createTempFile("tar-chain-escape-", ".tar")
        var escaped: Path? = null
        try {
            TarArchiveOutputStream(Files.newOutputStream(malicious)).use { tar ->
                tar.putArchiveEntry(TarArchiveEntry("sub/"))
                tar.closeArchiveEntry()
                val inner = TarArchiveEntry("sub/inner", TarArchiveEntry.LF_SYMLINK)
                inner.linkName = ".."
                tar.putArchiveEntry(inner)
                tar.closeArchiveEntry()
                val outer = TarArchiveEntry("outer", TarArchiveEntry.LF_SYMLINK)
                outer.linkName = "sub/inner/.."
                tar.putArchiveEntry(outer)
                tar.closeArchiveEntry()
                val content = "pwned".toByteArray()
                val child = TarArchiveEntry("outer/$marker")
                child.size = content.size.toLong()
                tar.putArchiveEntry(child)
                tar.write(content)
                tar.closeArchiveEntry()
            }

            TarVirtualFileSystem(
                malicious,
                inputStreamFactory = { Files.newInputStream(it) },
                outputStreamFactory = { Files.newOutputStream(it) },
            ).use { fs ->
                escaped = fs.root.toAbsolutePath().parent.resolve(marker)
                assertFalse("nothing must be written above the extraction root", Files.exists(escaped!!))
                val outer = fs.root.resolve("outer")
                assertFalse("the escaping link must not exist on disk", Files.isSymbolicLink(outer))
                assertTrue("child entry must be contained", Files.isRegularFile(outer.resolve(marker)))
                assumeTrue(
                    "symbolic link creation not permitted on this host",
                    Files.isSymbolicLink(fs.root.resolve("sub").resolve("inner")),
                )
            }
        } finally {
            escaped?.let { Files.deleteIfExists(it) }
            Files.deleteIfExists(malicious)
        }
    }

    @Test
    fun `entries are never written through a link created by the same archive`() {
        val real = Files.createTempFile("tar-link-first-", ".tar")
        try {
            TarArchiveOutputStream(Files.newOutputStream(real)).use { tar ->
                tar.putArchiveEntry(TarArchiveEntry("target/"))
                tar.closeArchiveEntry()
                val link = TarArchiveEntry("alias", TarArchiveEntry.LF_SYMLINK)
                link.linkName = "target"
                tar.putArchiveEntry(link)
                tar.closeArchiveEntry()
                val content = "x".toByteArray()
                val child = TarArchiveEntry("alias/file.txt")
                child.size = content.size.toLong()
                tar.putArchiveEntry(child)
                tar.write(content)
                tar.closeArchiveEntry()
            }
            TarVirtualFileSystem(
                real,
                inputStreamFactory = { Files.newInputStream(it) },
                outputStreamFactory = { Files.newOutputStream(it) },
            ).use { fs ->
                assertTrue(Files.isRegularFile(fs.root.resolve("alias").resolve("file.txt")))
                assertFalse(Files.exists(fs.root.resolve("target").resolve("file.txt")))
                assertFalse(Files.isSymbolicLink(fs.root.resolve("alias")))
            }
        } finally {
            Files.deleteIfExists(real)
        }
    }

    private fun makeUnreadableOrSkip(file: Path): AutoCloseable {
        try {
            val previous = Files.getPosixFilePermissions(file)
            Files.setPosixFilePermissions(file, emptySet())
            val restore = AutoCloseable { Files.setPosixFilePermissions(file, previous) }
            if (runCatching { Files.newInputStream(file).use { it.read() } }.isSuccess) {
                restore.close()
                assumeTrue("file stays readable without permissions (running as root?)", false)
            }
            return restore
        } catch (_: UnsupportedOperationException) {
        }
        val channel = java.nio.channels.FileChannel.open(file, java.nio.file.StandardOpenOption.READ, java.nio.file.StandardOpenOption.WRITE)
        val lock = channel.lock()
        val release = AutoCloseable {
            lock.release()
            channel.close()
        }
        if (runCatching { Files.newInputStream(file).use { it.read() } }.isSuccess) {
            release.close()
            assumeTrue("cannot make a file unreadable on this host", false)
        }
        return release
    }

    @Test
    fun `unreadable entry aborts the repack and leaves the original archive intact`() {
        val hello = vfs.root.resolve("mydir").resolve("hello.txt")
        vfs.materialize(hello)
        assertEquals("Hello from tar", Files.readString(hello))
        val original = Files.readAllBytes(tarPath)

        makeUnreadableOrSkip(hello).use {
            val thrown = runCatching {
                runBlocking { vfs.renameFile(vfs.root.resolve("root.txt"), "renamed.txt") }
            }.exceptionOrNull()

            assertNotNull("the repack failure must propagate instead of being swallowed", thrown)
            assertTrue("message must name the entry: ${thrown!!.message}", thrown.message!!.contains("mydir/hello.txt"))
            assertArrayEquals("the original archive must be untouched", original, Files.readAllBytes(tarPath))
            Files.list(tarPath.parent).use { stream ->
                assertEquals(0L, stream.filter { it.fileName.toString().startsWith("tc-repack-") }.count())
            }
        }
    }

    @Test
    fun `stream failure during repack keeps the stubs and the original archive`() {
        var failNextOpen = false
        val flaky = TarVirtualFileSystem(
            tarPath,
            inputStreamFactory = { path ->
                if (failNextOpen) throw IOException("simulated read failure")
                Files.newInputStream(path)
            },
            outputStreamFactory = { Files.newOutputStream(it) },
        )
        flaky.use { vfs ->
            val original = Files.readAllBytes(tarPath)
            failNextOpen = true
            val thrown = runCatching {
                runBlocking { vfs.renameFile(vfs.root.resolve("root.txt"), "renamed.txt") }
            }.exceptionOrNull()

            assertNotNull("a materialisation failure must abort the repack", thrown)
            assertTrue("message must explain the repack failure: ${thrown!!.message}", thrown.message!!.contains("simulated read failure"))
            assertArrayEquals("the original archive must be untouched", original, Files.readAllBytes(tarPath))
            assertTrue("the stub must survive the failed repack", Files.exists(vfs.root.resolve("mydir/hello.txt")))
            assertTrue(Files.exists(vfs.root.resolve("renamed.txt")))

            failNextOpen = false
            vfs.flush()
        }
        TarArchiveInputStream(Files.newInputStream(tarPath)).use { tar ->
            val contents = mutableMapOf<String, String>()
            var entry = tar.nextEntry
            while (entry != null) {
                if (!entry.isDirectory) contents[entry.name] = tar.readAllBytes().decodeToString()
                entry = tar.nextEntry
            }
            assertEquals(mapOf("mydir/hello.txt" to "Hello from tar", "renamed.txt" to "Root file"), contents)
        }
    }

    @Test
    fun `truncated tar aborts the repack instead of writing zero-filled stubs`() {
        val truncated = Files.readAllBytes(tarPath).copyOf(512 * 3)
        Files.write(tarPath, truncated)

        val thrown = runCatching {
            runBlocking { vfs.renameFile(vfs.root.resolve("root.txt"), "renamed.txt") }
        }.exceptionOrNull()

        assertNotNull("an entry missing from the archive must abort the repack", thrown)
        assertTrue("message must say why: ${thrown!!.message}", thrown.message!!.contains("changed by another program"))
        assertArrayEquals("the archive must not be rewritten", truncated, Files.readAllBytes(tarPath))
        assertTrue("nothing may be read by position from the changed archive", Files.readAllBytes(vfs.root.resolve("mydir/hello.txt")).all { it == 0.toByte() })
        assertTrue(Files.exists(vfs.root.resolve("renamed.txt")))
    }

    private fun tarOf(vararg names: String): Path {
        val path = Files.createTempFile("named-", ".tar")
        TarArchiveOutputStream(Files.newOutputStream(path)).use { out ->
            out.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX)
            for (name in names) {
                val bytes = name.toByteArray()
                val entry = TarArchiveEntry(name, true)
                entry.size = bytes.size.toLong()
                out.putArchiveEntry(entry)
                out.write(bytes)
                out.closeArchiveEntry()
            }
        }
        return path
    }

    private fun assertOpensReadOnlyAndSurvivesAFlush(archive: Path, unextractable: String) {
        try {
            val original = Files.readAllBytes(archive)
            TarVirtualFileSystem(
                archive,
                inputStreamFactory = { Files.newInputStream(it) },
                outputStreamFactory = { Files.newOutputStream(it) },
            ).use { tarVfs ->
                assertEquals(listOf(unextractable), tarVfs.unextractableEntries)
                assertTrue(tarVfs.isReadOnly)
                Files.writeString(tarVfs.root.resolve("added.txt"), "x")
                tarVfs.flush()
            }
            assertArrayEquals(original, Files.readAllBytes(archive))
        } finally {
            Files.deleteIfExists(archive)
        }
    }

    @Test
    fun `an entry whose name points outside the archive makes it read-only instead of vanishing on repack`() {
        assertOpensReadOnlyAndSurvivesAFlush(tarOf("a.txt", "../outside.txt"), "../outside.txt")
    }

    @Test
    fun `an entry whose name ends with a dot makes the archive read-only on windows`() {
        org.junit.Assume.assumeTrue(System.getProperty("os.name").startsWith("Windows"))
        assertOpensReadOnlyAndSurvivesAFlush(tarOf("a.txt", "notes."), "notes.")
    }

    @Test
    fun `entry that cannot be extracted makes the archive read-only instead of vanishing on repack`() {
        val shadowed = Files.createTempFile("shadowed-", ".tar")
        try {
            TarArchiveOutputStream(Files.newOutputStream(shadowed)).use { out ->
                for ((name, content) in listOf("a" to "file", "a/b" to "shadowed")) {
                    val bytes = content.toByteArray()
                    val entry = TarArchiveEntry(name)
                    entry.size = bytes.size.toLong()
                    out.putArchiveEntry(entry)
                    out.write(bytes)
                    out.closeArchiveEntry()
                }
            }
            val original = Files.readAllBytes(shadowed)
            TarVirtualFileSystem(
                shadowed,
                inputStreamFactory = { Files.newInputStream(it) },
                outputStreamFactory = { Files.newOutputStream(it) },
            ).use { tarVfs ->
                assertEquals(listOf("a/b"), tarVfs.unextractableEntries)
                assertTrue(tarVfs.isReadOnly)
                val renameFailure = runCatching { runBlocking { tarVfs.renameFile(tarVfs.root.resolve("a"), "c") } }.exceptionOrNull()
                assertTrue("rename must be refused: $renameFailure", renameFailure is UnsupportedOperationException)
                Files.writeString(tarVfs.root.resolve("a"), "edited")
                tarVfs.flush()
                assertArrayEquals("a read-only archive must never be repacked", original, Files.readAllBytes(shadowed))
            }
        } finally {
            Files.deleteIfExists(shadowed)
        }
    }
}
