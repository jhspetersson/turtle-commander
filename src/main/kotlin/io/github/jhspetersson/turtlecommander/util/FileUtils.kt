package io.github.jhspetersson.turtlecommander.util

import io.github.jhspetersson.turtlecommander.settings.FileSizeFormat
import io.github.jhspetersson.turtlecommander.settings.TurtleCommanderSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.nio.file.*
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.DosFileAttributeView
import java.nio.file.attribute.DosFileAttributes
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermissions
import java.util.Locale

internal fun isSameDirectoryEntry(first: Path, second: Path): Boolean = runCatching {
    val firstKey = Files.readAttributes(first, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS).fileKey()
    val secondKey = Files.readAttributes(second, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS).fileKey()
    if (firstKey != null && secondKey != null) {
        firstKey == secondKey && !areSeparateHardLinks(first, second)
    } else {
        first.toRealPath(LinkOption.NOFOLLOW_LINKS) == second.toRealPath(LinkOption.NOFOLLOW_LINKS)
    }
}.getOrDefault(false)

private fun areSeparateHardLinks(first: Path, second: Path): Boolean {
    if ((readFileNlink(first) ?: 1) <= 1) return false
    val sameName = first.fileName?.toString().equals(second.fileName?.toString(), ignoreCase = true)
    val firstParent = first.toAbsolutePath().parent
    val secondParent = second.toAbsolutePath().parent
    val sameFolder = firstParent == secondParent ||
        (firstParent != null && secondParent != null && Files.isSameFile(firstParent, secondParent))
    return !(sameName && sameFolder)
}

internal fun relativeLinkTarget(source: Path, linkDir: Path): Path {
    val absolute = source.toAbsolutePath().normalize()
    val from = runCatching { linkDir.toRealPath() }.getOrElse { linkDir.toAbsolutePath().normalize() }
    return try {
        from.relativize(absolute)
    } catch (_: IllegalArgumentException) {
        absolute
    }
}

internal fun renameInPlace(source: Path, target: Path): Path {
    val sameEntry = Files.exists(target, LinkOption.NOFOLLOW_LINKS) && isSameDirectoryEntry(source, target)
    return if (sameEntry) Files.move(source, target, StandardCopyOption.ATOMIC_MOVE) else Files.move(source, target)
}

internal fun linksBackToAncestor(dir: Path): Boolean {
    val real = runCatching { dir.toRealPath() }.getOrNull() ?: return false
    return generateSequence(dir.toAbsolutePath().parent) { it.parent }.any { ancestor ->
        runCatching { ancestor.toRealPath().startsWith(real) }.getOrDefault(false)
    }
}

internal fun descendUnlessCycle(dir: Path, attrs: BasicFileAttributes): FileVisitResult =
    if (attrs.isOther && linksBackToAncestor(dir)) FileVisitResult.SKIP_SUBTREE else FileVisitResult.CONTINUE

internal class DirectoryTotals(val bytes: Long, val files: Long, val directories: Long)

internal fun walkDirectoryTotals(directory: Path, isCancelled: () -> Boolean = { false }): DirectoryTotals {
    var bytes = 0L
    var files = 0L
    var directories = 0L
    try {
        Files.walkFileTree(directory, object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (isCancelled()) return FileVisitResult.TERMINATE
                if (dir == directory) return FileVisitResult.CONTINUE
                directories++
                return descendUnlessCycle(dir, attrs)
            }

            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (isCancelled()) return FileVisitResult.TERMINATE
                files++
                bytes += attrs.size()
                return FileVisitResult.CONTINUE
            }

            override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult = FileVisitResult.CONTINUE
        })
    } catch (_: Exception) {
    }
    return DirectoryTotals(bytes, files, directories)
}

suspend fun countFiles(
    sources: List<Path>,
    traverseJunctions: Boolean = true,
    isCancelled: () -> Boolean = { false },
): Int = withContext(Dispatchers.IO) {
    var count = 0
    var cancelled = false
    fun stopIfCancelled(): Boolean {
        if (isCancelled()) cancelled = true
        return cancelled
    }
    for (source in sources) {
        if (cancelled) break
        if (Files.isDirectory(source)) {
            Files.walkFileTree(source, object : SimpleFileVisitor<Path>() {
                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    if (stopIfCancelled()) return FileVisitResult.TERMINATE
                    count++
                    return FileVisitResult.CONTINUE
                }
                override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                    if (stopIfCancelled()) return FileVisitResult.TERMINATE
                    if (attrs.isOther) {
                        if (!traverseJunctions) {
                            count++
                            return FileVisitResult.SKIP_SUBTREE
                        }
                        if (linksBackToAncestor(dir)) return FileVisitResult.SKIP_SUBTREE
                    }
                    count++
                    return FileVisitResult.CONTINUE
                }
                override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult {
                    return FileVisitResult.CONTINUE
                }
            })
        } else {
            if (stopIfCancelled()) break
            count++
        }
    }
    count
}

/**
 * If [pattern] looks like plain text (contains none of `* ? [ .`), wrap it with `*…*` so a
 * substring match works through `glob:` `PathMatcher.matches`. Otherwise return it verbatim
 * so the user's intent — wildcards, character classes, or a literal filename with an
 * extension — is respected as an anchored full match.
 *
 * Used by both the FileTab quick filter and the search dialog so typing `foo?` or `foo.txt`
 * behaves the same in both places. The union of metacharacters (`* ? [`) plus `.` covers the
 * historical rules of both call sites:
 *
 *  - `* ? [` are glob metacharacters — when present the user typed a real glob and substring
 *    wrapping would either be redundant or actively wrong.
 *  - `.` is treated as a "this is an exact filename, not a substring" hint — `report.pdf`
 *    matches a file literally named that, not `oldreport.pdf.bak`.
 */
fun wrapAsSubstringGlobIfPlain(pattern: String): String {
    val hasGlobMeta = pattern.any { it == '*' || it == '?' || it == '[' || it == '.' }
    return if (hasGlobMeta) pattern else "*$pattern*"
}

fun fileErrorMessage(error: Exception): String {
    return when (error) {
        is AccessDeniedException -> "Access denied: ${error.file}"
        else -> error.message ?: error.javaClass.simpleName
    }
}

/**
 * Default-overload caller. Reads the user-configured [FileSizeFormat] from settings,
 * falling back to [FileSizeFormat.AUTO_BINARY] when the application service isn't
 * available (e.g. headless unit tests). The fallback matches the historical hardcoded
 * behavior so existing tests and external consumers see unchanged output by default.
 */
fun formatSize(bytes: Long): String {
    val format = runCatching { TurtleCommanderSettings.getInstance().getFileSizeFormat() }
        .getOrDefault(FileSizeFormat.AUTO_BINARY)
    return formatSize(bytes, format)
}

fun formatSize(bytes: Long, format: FileSizeFormat): String = when (format) {
    FileSizeFormat.BYTES -> "%,d".format(bytes)
    FileSizeFormat.AUTO_BINARY -> autoFormatSize(bytes, 1024.0, BINARY_UNITS)
    FileSizeFormat.AUTO_SI -> autoFormatSize(bytes, 1000.0, SI_UNITS)
}

/**
 * Always-human-readable size for drive/free-space displays, where a raw byte count
 * (hundreds of gigabytes as a 12-digit number) is unreadable even when the user
 * prefers [FileSizeFormat.BYTES] for per-file sizes. Keeps the user's SI vs binary
 * unit choice when they picked an auto mode; the BYTES setting falls back to binary.
 */
fun formatSizeAuto(bytes: Long): String {
    val format = runCatching { TurtleCommanderSettings.getInstance().getFileSizeFormat() }
        .getOrDefault(FileSizeFormat.AUTO_BINARY)
    return when (format) {
        FileSizeFormat.AUTO_SI -> formatSize(bytes, FileSizeFormat.AUTO_SI)
        else -> formatSize(bytes, FileSizeFormat.AUTO_BINARY)
    }
}

private val BINARY_UNITS = arrayOf("B", "KiB", "MiB", "GiB", "TiB")
private val SI_UNITS = arrayOf("B", "kB", "MB", "GB", "TB")

private fun autoFormatSize(bytes: Long, base: Double, units: Array<String>): String {
    if (bytes < base) return "$bytes ${units[0]}"
    var size = bytes / base
    var i = 1
    while (size >= base && i < units.size - 1) {
        size /= base
        i++
    }
    if (i < units.size - 1 && String.format(Locale.ROOT, "%.1f", size).toDouble() >= base) {
        size /= base
        i++
    }
    return String.format(Locale.ROOT, "%.1f %s", size, units[i])
}

fun readFileOwner(path: Path): String {
    return try {
        Files.getOwner(path).name ?: ""
    } catch (_: Exception) {
        ""
    }
}

/**
 * Reads the Unix inode number (`unix:ino`). Returns null on filesystems that don't
 * expose it (e.g. Windows, where the attribute view is unsupported) or on any I/O error.
 */
fun readFileInode(path: Path): Long? {
    return try {
        Files.getAttribute(path, "unix:ino") as? Long
    } catch (_: Exception) {
        null
    }
}

/**
 * Reads the hard-link count (`unix:nlink`). Returns null on filesystems that don't
 * expose it (e.g. Windows, where the attribute view is unsupported) or on any I/O error.
 */
fun readFileNlink(path: Path): Int? {
    return try {
        Files.getAttribute(path, "unix:nlink") as? Int
    } catch (_: Exception) {
        null
    }
}

class UnixEntryAttributes(
    val owner: String,
    val group: String,
    val permissions: String,
    val inode: Long?,
    val nlink: Int?,
)

fun readUnixEntryAttributes(path: Path): UnixEntryAttributes? = try {
    val read = Files.readAttributes(path, "unix:mode,owner,group,ino,nlink")
    val mode = read["mode"] as? Int
    if (mode == null) {
        null
    } else {
        UnixEntryAttributes(
            owner = (read["owner"] as? java.security.Principal)?.name.orEmpty(),
            group = (read["group"] as? java.security.Principal)?.name.orEmpty(),
            permissions = formatPosixMode(mode),
            inode = read["ino"] as? Long,
            nlink = read["nlink"] as? Int,
        )
    }
} catch (_: Exception) {
    null
}

fun readFileGroup(path: Path): String {
    return try {
        val posixView = Files.getFileAttributeView(path, PosixFileAttributeView::class.java)
        posixView?.readAttributes()?.group()?.name ?: ""
    } catch (_: Exception) {
        ""
    }
}

fun readFilePermissions(path: Path, isWindows: Boolean): String {
    return try {
        if (isWindows) {
            val attrs = Files.readAttributes(path, DosFileAttributes::class.java)
            buildString {
                if (attrs.isReadOnly) append('R')
                if (attrs.isHidden) append('H')
                if (attrs.isSystem) append('S')
                if (attrs.isArchive) append('A')
            }
        } else {
            // Prefer the raw mode so setuid/setgid/sticky bits show up in ls style
            // (e.g. `rwsr-xr-t`). The `unix` attribute view is available on Linux and macOS;
            // if it isn't, fall back to the standard 9-bit permission set, which renders the
            // same rwx string minus the special bits.
            val mode = try {
                Files.getAttribute(path, "unix:mode") as? Int
            } catch (_: Exception) {
                null
            }
            if (mode != null) {
                formatPosixMode(mode)
            } else {
                PosixFilePermissions.toString(Files.getPosixFilePermissions(path))
            }
        }
    } catch (_: Exception) {
        ""
    }
}

private const val S_IFMT = 0xF000  // 0170000 type mask
private const val S_IFIFO = 0x1000 // 0010000 named pipe (FIFO)

fun isNamedPipe(path: Path): Boolean {
    return try {
        val mode = Files.getAttribute(path, "unix:mode") as? Int ?: return false
        isNamedPipeMode(mode)
    } catch (_: Exception) {
        false
    }
}

internal fun isNamedPipeMode(mode: Int): Boolean = (mode and S_IFMT) == S_IFIFO

// POSIX mode bits (octal in comments) used to render the permissions string.
private const val S_ISUID = 0x800 // 04000 setuid
private const val S_ISGID = 0x400 // 02000 setgid
private const val S_ISVTX = 0x200 // 01000 sticky
private const val S_IRUSR = 0x100 // 0400
private const val S_IWUSR = 0x080 // 0200
private const val S_IXUSR = 0x040 // 0100
private const val S_IRGRP = 0x020 // 0040
private const val S_IWGRP = 0x010 // 0020
private const val S_IXGRP = 0x008 // 0010
private const val S_IROTH = 0x004 // 0004
private const val S_IWOTH = 0x002 // 0002
private const val S_IXOTH = 0x001 // 0001

/**
 * Renders a Unix file mode as the 9-character `ls`-style permission string, including the
 * setuid/setgid/sticky substitutions in the execute positions: `s`/`S` for setuid (owner)
 * and setgid (group), `t`/`T` for the sticky bit (others). Uppercase means the special bit
 * is set but the underlying execute bit is not. Only the low permission bits are read; the
 * file-type bits in the high nibble are ignored.
 */
internal fun formatPosixMode(mode: Int): String = buildString(9) {
    append(if (mode and S_IRUSR != 0) 'r' else '-')
    append(if (mode and S_IWUSR != 0) 'w' else '-')
    append(specialExecChar(mode and S_IXUSR != 0, mode and S_ISUID != 0, 's', 'S'))
    append(if (mode and S_IRGRP != 0) 'r' else '-')
    append(if (mode and S_IWGRP != 0) 'w' else '-')
    append(specialExecChar(mode and S_IXGRP != 0, mode and S_ISGID != 0, 's', 'S'))
    append(if (mode and S_IROTH != 0) 'r' else '-')
    append(if (mode and S_IWOTH != 0) 'w' else '-')
    append(specialExecChar(mode and S_IXOTH != 0, mode and S_ISVTX != 0, 't', 'T'))
}

private fun specialExecChar(executeSet: Boolean, specialSet: Boolean, onChar: Char, offChar: Char): Char = when {
    specialSet -> if (executeSet) onChar else offChar
    executeSet -> 'x'
    else -> '-'
}

/**
 * Maps a raw Unix file mode to the OS-agnostic [PermissionFlag] set used by the search
 * permissions filter, including the setuid/setgid/sticky special bits. The fallback path in
 * [readFilePermissionFlags] uses [java.nio.file.Files.getPosixFilePermissions], which cannot
 * represent the special bits; this raw-mode path is preferred so they can be filtered on.
 */
internal fun posixModeToFlags(mode: Int): Set<PermissionFlag> = buildSet {
    if (mode and S_IRUSR != 0) add(PermissionFlag.OWNER_READ)
    if (mode and S_IWUSR != 0) add(PermissionFlag.OWNER_WRITE)
    if (mode and S_IXUSR != 0) add(PermissionFlag.OWNER_EXECUTE)
    if (mode and S_IRGRP != 0) add(PermissionFlag.GROUP_READ)
    if (mode and S_IWGRP != 0) add(PermissionFlag.GROUP_WRITE)
    if (mode and S_IXGRP != 0) add(PermissionFlag.GROUP_EXECUTE)
    if (mode and S_IROTH != 0) add(PermissionFlag.OTHERS_READ)
    if (mode and S_IWOTH != 0) add(PermissionFlag.OTHERS_WRITE)
    if (mode and S_IXOTH != 0) add(PermissionFlag.OTHERS_EXECUTE)
    if (mode and S_ISUID != 0) add(PermissionFlag.SETUID)
    if (mode and S_ISGID != 0) add(PermissionFlag.SETGID)
    if (mode and S_ISVTX != 0) add(PermissionFlag.STICKY)
}

private fun readOnlyView(path: Path): DosFileAttributeView? =
    runCatching { Files.getFileAttributeView(path, DosFileAttributeView::class.java, LinkOption.NOFOLLOW_LINKS) }.getOrNull()

private fun clearReadOnly(path: Path): Boolean = runCatching {
    val view = readOnlyView(path) ?: return false
    if (!view.readAttributes().isReadOnly) return false
    view.setReadOnly(false)
    true
}.getOrDefault(false)

internal fun <T> withReadOnlyCleared(path: Path, action: () -> T): T =
    try {
        action()
    } catch (denied: java.nio.file.AccessDeniedException) {
        if (!clearReadOnly(path)) throw denied
        try {
            action()
        } catch (e: Exception) {
            runCatching { readOnlyView(path)?.setReadOnly(true) }
            throw e
        }
    }

internal fun isDirectoryLink(link: Path): Boolean {
    if (java.io.File.separatorChar != '\\') return false
    val attributes = runCatching { Files.getAttribute(link, "dos:attributes", LinkOption.NOFOLLOW_LINKS) as? Int }.getOrNull()
    return attributes != null && attributes and 0x10 != 0
}

internal fun createSymbolicLinkOfKind(link: Path, linkTarget: Path, directoryLink: Boolean) {
    if (java.io.File.separatorChar != '\\') {
        Files.createSymbolicLink(link, linkTarget)
        return
    }
    val resolved = (link.parent ?: link).resolve(linkTarget).normalize()
    if (Files.isDirectory(resolved) == directoryLink) {
        Files.createSymbolicLink(link, linkTarget)
        return
    }
    if (!linkTarget.isAbsolute && createLinkInScratch(link, linkTarget, directoryLink)) return
    if (createLinkWithShell(link, linkTarget, directoryLink)) return
    Files.createSymbolicLink(link, linkTarget)
}

private fun createLinkInScratch(link: Path, linkTarget: Path, directoryLink: Boolean): Boolean {
    val scratch = stagingSibling(link, "link")
    return try {
        val levelsUp = linkTarget.normalize().takeWhile { it.toString() == ".." }.count()
        var holder = scratch
        repeat(levelsUp) { holder = holder.resolve("d") }
        Files.createDirectories(holder)
        val stand = holder.resolve(linkTarget).normalize()
        if (!stand.startsWith(scratch)) return false
        if (directoryLink) Files.createDirectories(stand)
        val staged = holder.resolve(link.fileName)
        Files.createSymbolicLink(staged, linkTarget)
        Files.move(staged, link)
        true
    } catch (_: Exception) {
        false
    } finally {
        runCatching {
            Files.walk(scratch).use { stream ->
                stream.sorted(Comparator.reverseOrder()).forEach { runCatching { Files.delete(it) } }
            }
        }
    }
}

private const val SHELL_SPECIAL = "\"%&|<>^!"

private fun createLinkWithShell(link: Path, linkTarget: Path, directoryLink: Boolean): Boolean {
    val linkText = link.toString()
    val targetText = linkTarget.toString()
    if (linkText.any { it in SHELL_SPECIAL } || targetText.any { it in SHELL_SPECIAL }) return false
    return try {
        val command = buildList {
            add("cmd")
            add("/c")
            add("mklink")
            if (directoryLink) add("/D")
            add("\"$linkText\"")
            add("\"$targetText\"")
        }
        val process = ProcessBuilder(command).redirectErrorStream(true).start()
        process.outputStream.close()
        process.inputStream.readBytes()
        process.waitFor() == 0 && Files.isSymbolicLink(link)
    } catch (_: Exception) {
        false
    }
}

internal fun stagingToken(): String = java.util.UUID.randomUUID().toString().take(8)

internal fun stagingSibling(target: Path, kind: String, token: String = stagingToken(), tail: String = ".tmp"): Path =
    target.resolveSibling("tc-$kind-$token$tail")

internal fun deleteClearingReadOnly(path: Path) = withReadOnlyCleared(path) { Files.delete(path) }

internal fun deleteIfExistsClearingReadOnly(path: Path): Boolean = withReadOnlyCleared(path) { Files.deleteIfExists(path) }

internal fun isPipeOrDevice(path: Path): Boolean = runCatching {
    if (java.io.File.separatorChar != '/') return false
    val attrs = Files.readAttributes(path, BasicFileAttributes::class.java)
    attrs.isOther && !attrs.isDirectory
}.getOrDefault(false)

internal fun refusePipeOrDevice(path: Path) {
    if (isPipeOrDevice(path)) {
        throw IOException("\"${path.fileName}\" is a named pipe or device and cannot be read as a file")
    }
}
