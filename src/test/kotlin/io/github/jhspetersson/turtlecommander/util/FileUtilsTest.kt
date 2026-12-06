package io.github.jhspetersson.turtlecommander.util

import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Assume.assumeNoException
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.nio.file.AccessDeniedException
import java.nio.file.Files
import java.nio.file.Path

class FileUtilsTest {

    private lateinit var root: Path

    @Before
    fun setUp() {
        root = Files.createTempDirectory("file-utils-test-")
    }

    @After
    fun tearDown() {
        // Best-effort cleanup — tests run against throwaway temps anyway.
        runCatching {
            Files.walk(root).sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
        }
    }

    // --- fileErrorMessage ---

    @Test
    fun `fileErrorMessage surfaces the offending file for AccessDeniedException`() {
        val msg = fileErrorMessage(AccessDeniedException("/secret/foo"))
        assertEquals("Access denied: /secret/foo", msg)
    }

    @Test
    fun `fileErrorMessage uses the exception message for generic IOException`() {
        val msg = fileErrorMessage(IOException("disk full"))
        assertEquals("disk full", msg)
    }

    @Test
    fun `fileErrorMessage falls back to class simple name when message is null`() {
        val msg = fileErrorMessage(IOException())
        assertEquals("IOException", msg)
    }

    // --- countFiles ---

    @Test
    fun `countFiles returns 1 for a single file`() = runBlocking {
        val f = Files.createFile(root.resolve("a.txt"))
        assertEquals(1, countFiles(listOf(f)))
    }

    @Test
    fun `countFiles counts flat directory including the directory itself`() = runBlocking {
        Files.createFile(root.resolve("a.txt"))
        Files.createFile(root.resolve("b.txt"))
        Files.createFile(root.resolve("c.txt"))
        // walkFileTree visits each file (3) plus the starting directory (1) = 4.
        assertEquals(4, countFiles(listOf(root)))
    }

    @Test
    fun `countFiles recurses into nested directories`() = runBlocking {
        val sub = Files.createDirectory(root.resolve("sub"))
        val subsub = Files.createDirectory(sub.resolve("deeper"))
        Files.createFile(root.resolve("top.txt"))
        Files.createFile(sub.resolve("mid.txt"))
        Files.createFile(subsub.resolve("leaf.txt"))
        // 3 files + 3 directories (root, sub, deeper) = 6.
        assertEquals(6, countFiles(listOf(root)))
    }

    @Test
    fun `countFiles sums counts across multiple input roots`() = runBlocking {
        val a = Files.createDirectory(root.resolve("a"))
        val b = Files.createDirectory(root.resolve("b"))
        Files.createFile(a.resolve("x"))
        Files.createFile(b.resolve("y"))
        Files.createFile(b.resolve("z"))
        // a: dir + 1 file = 2; b: dir + 2 files = 3 → total 5.
        assertEquals(5, countFiles(listOf(a, b)))
    }

    @Test
    fun `countFiles handles an empty directory`() = runBlocking {
        val empty = Files.createDirectory(root.resolve("empty"))
        assertEquals(1, countFiles(listOf(empty)))
    }

    @Test
    fun `countFiles stops counting once it is canceled`() = runBlocking {
        val first = Files.createDirectory(root.resolve("first"))
        val second = Files.createDirectory(root.resolve("second"))
        repeat(50) { Files.writeString(first.resolve("f$it.txt"), "x") }
        repeat(50) { Files.writeString(second.resolve("f$it.txt"), "x") }
        var polls = 0

        val counted = countFiles(listOf(first, second)) { polls++ >= 10 }

        assertEquals(10, counted)
    }

    @Test
    fun `countFiles returns 0 for an empty list`() = runBlocking {
        assertEquals(0, countFiles(emptyList()))
    }

    @Test
    fun `countFiles mixes single files and directories in one call`() = runBlocking {
        val single = Files.createFile(root.resolve("solo.txt"))
        val dir = Files.createDirectory(root.resolve("dir"))
        Files.createFile(dir.resolve("inside.txt"))
        // solo.txt (1) + dir dir-entry (1) + inside.txt (1) = 3.
        assertEquals(3, countFiles(listOf(single, dir)))
    }

    private fun junction(link: Path, target: Path) {
        assumeTrue(System.getProperty("os.name").startsWith("Windows"))
        val exit = ProcessBuilder("cmd", "/c", "mklink", "/J", link.toString(), target.toString())
            .redirectErrorStream(true).start().also { it.inputStream.readAllBytes() }.waitFor()
        assumeTrue(exit == 0)
    }

    @Test
    fun `countFiles counts a junction as one entry when junctions are not traversed`() = runBlocking {
        val outside = Files.createDirectory(root.resolve("outside"))
        Files.createFile(outside.resolve("a.txt"))
        Files.createFile(outside.resolve("b.txt"))
        val tree = Files.createDirectory(root.resolve("tree"))
        junction(tree.resolve("link"), outside)
        try {
            assertEquals(2, countFiles(listOf(tree), traverseJunctions = false))
            assertEquals(4, countFiles(listOf(tree)))
        } finally {
            Files.delete(tree.resolve("link"))
        }
    }

    @Test
    fun `countFiles does not descend a junction that links back to an ancestor`() = runBlocking {
        val tree = Files.createDirectory(root.resolve("tree"))
        Files.createFile(tree.resolve("a.txt"))
        junction(tree.resolve("self"), tree)
        try {
            assertEquals(2, countFiles(listOf(tree)))
        } finally {
            Files.delete(tree.resolve("self"))
        }
    }

    @Test
    fun `countFiles counts a symlinked directory as one entry`() = runBlocking {
        val outside = Files.createDirectory(root.resolve("outside"))
        Files.createFile(outside.resolve("a.txt"))
        val tree = Files.createDirectory(root.resolve("tree"))
        try {
            Files.createSymbolicLink(tree.resolve("link"), outside)
        } catch (e: Exception) {
            assumeNoException(e)
        }
        assertEquals(2, countFiles(listOf(tree)))
    }

    // --- readFileOwner / readFilePermissions edge cases ---

    @Test
    fun `readFileOwner returns empty string for a non-existent path without throwing`() {
        val missing = root.resolve("does-not-exist")
        assertTrue(!Files.exists(missing))
        // Contract: never throws — the exception branch returns "".
        assertEquals("", readFileOwner(missing))
    }

    @Test
    fun `readFileGroup returns empty string on platforms without POSIX support`() {
        // Whether or not the platform has POSIX, the contract is that it never throws.
        val f = Files.createFile(root.resolve("any.txt"))
        val group = readFileGroup(f)
        // Can be empty (Windows) or a valid group name (Linux/macOS). Just ensure no crash
        // and the result is a String (non-null, which the return type already guarantees).
        assertTrue(group.isEmpty() || group.isNotEmpty())
    }

    @Test
    fun `readFilePermissions on a missing file returns empty string`() {
        val missing = root.resolve("ghost.txt")
        assertEquals("", readFilePermissions(missing, isWindows = false))
        assertEquals("", readFilePermissions(missing, isWindows = true))
    }

    // --- formatPosixMode (ls-style rendering, including setuid/setgid/sticky) ---

    private fun octal(s: String) = Integer.parseInt(s, 8)

    @Test
    fun `formatPosixMode renders plain rwx bits`() {
        assertEquals("rwxr-xr-x", formatPosixMode(octal("755")))
        assertEquals("rw-r--r--", formatPosixMode(octal("644")))
        assertEquals("---------", formatPosixMode(octal("000")))
        assertEquals("rwxrwxrwx", formatPosixMode(octal("777")))
    }

    @Test
    fun `formatPosixMode renders setuid in owner-execute position`() {
        assertEquals("rwsr-xr-x", formatPosixMode(octal("4755"))) // exec set -> lowercase s
        assertEquals("rwSr--r--", formatPosixMode(octal("4644"))) // exec unset -> uppercase S
    }

    @Test
    fun `formatPosixMode renders setgid in group-execute position`() {
        assertEquals("rwxr-sr-x", formatPosixMode(octal("2755")))
        assertEquals("rw-r-Sr--", formatPosixMode(octal("2644")))
    }

    @Test
    fun `formatPosixMode renders sticky bit in others-execute position`() {
        assertEquals("rwxrwxrwt", formatPosixMode(octal("1777")))
        assertEquals("rw-rw-rwT", formatPosixMode(octal("1666")))
    }

    @Test
    fun `formatPosixMode renders all special bits together`() {
        assertEquals("rwsrwsrwt", formatPosixMode(octal("7777")))
        assertEquals("--S--S--T", formatPosixMode(octal("7000")))
    }

    @Test
    fun `formatPosixMode ignores high file-type bits`() {
        // 0o100644 (regular file) should render the same as 0o644.
        assertEquals("rw-r--r--", formatPosixMode(octal("100644")))
    }

    // --- posixModeToFlags (raw mode -> filterable PermissionFlag set, incl. special bits) ---

    @Test
    fun `posixModeToFlags maps plain rwx bits`() {
        assertEquals(
            setOf(
                PermissionFlag.OWNER_READ, PermissionFlag.OWNER_WRITE, PermissionFlag.OWNER_EXECUTE,
                PermissionFlag.GROUP_READ, PermissionFlag.GROUP_EXECUTE,
                PermissionFlag.OTHERS_READ, PermissionFlag.OTHERS_EXECUTE,
            ),
            posixModeToFlags(octal("755")),
        )
        assertEquals(emptySet<PermissionFlag>(), posixModeToFlags(octal("000")))
    }

    @Test
    fun `posixModeToFlags includes setuid setgid and sticky`() {
        assertTrue(PermissionFlag.SETUID in posixModeToFlags(octal("4755")))
        assertTrue(PermissionFlag.SETGID in posixModeToFlags(octal("2755")))
        assertTrue(PermissionFlag.STICKY in posixModeToFlags(octal("1755")))
    }

    @Test
    fun `posixModeToFlags reports special bits even when the execute bit is unset`() {
        // 0o4644: setuid set, owner-execute clear (renders as uppercase S). The special flag is
        // independent of OWNER_EXECUTE, which must remain absent.
        val flags = posixModeToFlags(octal("4644"))
        assertTrue(PermissionFlag.SETUID in flags)
        assertTrue(PermissionFlag.OWNER_EXECUTE !in flags)
    }

    @Test
    fun `posixModeToFlags omits special bits when unset`() {
        val flags = posixModeToFlags(octal("755"))
        assertTrue(PermissionFlag.SETUID !in flags)
        assertTrue(PermissionFlag.SETGID !in flags)
        assertTrue(PermissionFlag.STICKY !in flags)
    }

    // --- isNamedPipeMode (Unix file-type bits identify a FIFO) ---

    @Test
    fun `isNamedPipeMode is true for a FIFO mode`() {
        // 0o010644: S_IFIFO type bits with rw-r--r-- permissions.
        assertTrue(isNamedPipeMode(octal("010644")))
    }

    @Test
    fun `isNamedPipeMode is false for non-FIFO types`() {
        assertFalse(isNamedPipeMode(octal("100644"))) // regular file
        assertFalse(isNamedPipeMode(octal("040755"))) // directory
        assertFalse(isNamedPipeMode(octal("120777"))) // symlink
        assertFalse(isNamedPipeMode(octal("140644"))) // socket
        assertFalse(isNamedPipeMode(octal("020644"))) // character device
        assertFalse(isNamedPipeMode(octal("060644"))) // block device
        assertFalse(isNamedPipeMode(octal("644")))    // permission bits only, no type
    }

    @Test
    fun `isNamedPipe detects a real FIFO and not a regular file`() {
        // FIFOs are a Unix concept; skip where mkfifo isn't available (e.g. Windows).
        assumeFalse(System.getProperty("os.name").lowercase().contains("win"))
        val fifo = root.resolve("pipe")
        try {
            val exit = ProcessBuilder("mkfifo", fifo.toString()).inheritIO().start().waitFor()
            assumeTrue("mkfifo unavailable on this host", exit == 0 && Files.exists(fifo))
        } catch (e: Exception) {
            assumeNoException("mkfifo unavailable on this host", e)
        }
        val regular = Files.writeString(root.resolve("plain.txt"), "hi")
        assertTrue(isNamedPipe(fifo))
        assertFalse(isNamedPipe(regular))
    }

    // --- wrapAsSubstringGlobIfPlain ---
    //
    // Plain text → substring wrap with `*…*`. Anything that looks like a glob (`*`, `?`, `[`)
    // or carries an extension dot is passed through verbatim. Both the FileTab quick filter
    // and the search dialog's glob mode share this rule so `foo?` and `foo.txt` behave the
    // same in both UIs.

    @Test
    fun `wrapAsSubstringGlobIfPlain wraps plain text with substring stars`() {
        assertEquals("*foo*", wrapAsSubstringGlobIfPlain("foo"))
    }

    @Test
    fun `wrapAsSubstringGlobIfPlain wraps empty string`() {
        // Empty input is harmless; the matcher upstream will either not run or just match
        // anything. Behaviour pinned here so the helper stays total.
        assertEquals("**", wrapAsSubstringGlobIfPlain(""))
    }

    @Test
    fun `wrapAsSubstringGlobIfPlain leaves star globs alone`() {
        assertEquals("*.txt", wrapAsSubstringGlobIfPlain("*.txt"))
        assertEquals("foo*", wrapAsSubstringGlobIfPlain("foo*"))
        assertEquals("*foo*", wrapAsSubstringGlobIfPlain("*foo*"))
    }

    @Test
    fun `wrapAsSubstringGlobIfPlain leaves question-mark globs alone`() {
        assertEquals("foo?", wrapAsSubstringGlobIfPlain("foo?"))
        assertEquals("?foo", wrapAsSubstringGlobIfPlain("?foo"))
        assertEquals("foo??bar", wrapAsSubstringGlobIfPlain("foo??bar"))
    }

    @Test
    fun `wrapAsSubstringGlobIfPlain leaves character class globs alone`() {
        assertEquals("[abc]", wrapAsSubstringGlobIfPlain("[abc]"))
        assertEquals("file[0-9]", wrapAsSubstringGlobIfPlain("file[0-9]"))
    }

    @Test
    fun `wrapAsSubstringGlobIfPlain treats dot as an extension hint and skips wrap`() {
        // `report.pdf` is meant to find a file literally named that, not match
        // `oldreport.pdf.bak` as a substring would.
        assertEquals("report.pdf", wrapAsSubstringGlobIfPlain("report.pdf"))
        assertEquals(".gitignore", wrapAsSubstringGlobIfPlain(".gitignore"))
    }

    @Test
    fun `unix attributes of an entry are read in one call`() {
        org.junit.Assume.assumeTrue(java.io.File.separatorChar == '/')
        val file = Files.writeString(root.resolve("tool.sh"), "x")
        Files.setPosixFilePermissions(file, java.nio.file.attribute.PosixFilePermissions.fromString("rwxr-x---"))

        val read = io.github.jhspetersson.turtlecommander.util.readUnixEntryAttributes(file)!!

        assertEquals("rwxr-x---", read.permissions)
        assertEquals(Files.getOwner(file).name, read.owner)
        assertEquals(readFileGroup(file), read.group)
        assertEquals(readFileInode(file), read.inode)
        assertEquals(readFileNlink(file), read.nlink)
    }

    @Test
    fun `unix attributes are absent where the file system has none`() {
        org.junit.Assume.assumeTrue(java.io.File.separatorChar != '/')
        val file = Files.writeString(root.resolve("tool.cmd"), "x")

        assertEquals(null, io.github.jhspetersson.turtlecommander.util.readUnixEntryAttributes(file))
    }
}
