package io.github.jhspetersson.turtlecommander.service
import java.util.concurrent.locks.LockSupport
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.fileTypes.UnknownFileType
import com.intellij.openapi.util.SystemInfo
import io.github.jhspetersson.turtlecommander.util.PermissionFlag
import io.github.jhspetersson.turtlecommander.util.descendUnlessCycle
import io.github.jhspetersson.turtlecommander.util.isNamedPipe
import io.github.jhspetersson.turtlecommander.util.isPipeOrDevice
import io.github.jhspetersson.turtlecommander.util.readFileGroup
import io.github.jhspetersson.turtlecommander.util.readFileOwner
import io.github.jhspetersson.turtlecommander.util.readFilePermissionFlags
import io.github.jhspetersson.turtlecommander.util.readFilePermissions
import io.github.jhspetersson.turtlecommander.util.globToRegex
import io.github.jhspetersson.turtlecommander.util.wrapAsSubstringGlobIfPlain
import io.github.jhspetersson.turtlecommander.dialog.DateFilterMode
import io.github.jhspetersson.turtlecommander.dialog.DateFilter
import io.github.jhspetersson.turtlecommander.dialog.PermissionsFilter
import io.github.jhspetersson.turtlecommander.dialog.PermissionsFilterMode
import io.github.jhspetersson.turtlecommander.dialog.ResultKind
import io.github.jhspetersson.turtlecommander.dialog.SizeFilterMode
import io.github.jhspetersson.turtlecommander.dialog.SizeFilter
import io.github.jhspetersson.turtlecommander.dialog.SymlinkSearchFilter
import io.github.jhspetersson.turtlecommander.dialog.NamePatternMode
import io.github.jhspetersson.turtlecommander.dialog.FileSearchCriteria
import io.github.jhspetersson.turtlecommander.model.FileEntry
import io.github.jhspetersson.turtlecommander.vfs.OpenVfsRegistry

import java.io.IOException
import java.io.InputStreamReader
import java.nio.charset.Charset
import java.nio.charset.MalformedInputException
import java.nio.file.FileVisitResult
import java.nio.file.FileVisitor
import java.nio.file.SimpleFileVisitor
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import kotlin.math.abs


open class FileSearchService(
    private val criteria: FileSearchCriteria,
    private val isWindows: Boolean = SystemInfo.isWindows,
    private val ownerReader: (Path) -> String = ::readFileOwner,
    private val groupReader: (Path) -> String = ::readFileGroup,
    private val permissionsFlagReader: (Path) -> Set<PermissionFlag> = { readFilePermissionFlags(it, isWindows) },
) {
    @Volatile
    var paused = false

    class InvalidPatternException(message: String, cause: Throwable) : Exception(message, cause)

    open fun search(
        onResult: (FileEntry) -> Unit,
        isCancelled: () -> Boolean,
        onProgress: (scannedCount: Int, currentDir: String) -> Unit,
    ) {
        val nameMatcher = compileNameMatcher(criteria)

        var scannedCount = 0
        val start = resolveWalkRoot(criteria.rootPath)
        prefetchArchiveContent(start, nameMatcher, isCancelled)

        Files.walkFileTree(start, object : FileVisitor<Path> {
            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (isCancelled()) return FileVisitResult.TERMINATE
                waitWhilePaused(isCancelled)
                scannedCount++
                if (scannedCount % 50 == 0) {
                    onProgress(scannedCount, dir.toString())
                }
                if (dir != start) {
                    checkAndReport(dir, attrs, nameMatcher, onResult, isCancelled)
                    return descendUnlessCycle(dir, attrs)
                }
                return FileVisitResult.CONTINUE
            }

            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (isCancelled()) return FileVisitResult.TERMINATE
                waitWhilePaused(isCancelled)
                scannedCount++
                if (scannedCount % 50 == 0) {
                    onProgress(scannedCount, file.parent?.toString() ?: "")
                }
                checkAndReport(file, attrs, nameMatcher, onResult, isCancelled)
                return FileVisitResult.CONTINUE
            }

            override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult {
                if (isCancelled()) return FileVisitResult.TERMINATE
                return FileVisitResult.CONTINUE
            }

            override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                if (isCancelled()) return FileVisitResult.TERMINATE
                return FileVisitResult.CONTINUE
            }
        })

        onProgress(scannedCount, "")
    }

    private class MetadataMatch(val owner: String, val group: String)

    private fun isFolder(path: Path, attrs: BasicFileAttributes): Boolean =
        attrs.isDirectory || (attrs.isSymbolicLink && Files.isDirectory(path))

    private fun prefetchArchiveContent(start: Path, nameMatcher: ((String) -> Boolean)?, isCancelled: () -> Boolean) {
        if (criteria.contentPattern == null || criteria.resultKind == ResultKind.DIRS) return
        if (!OpenVfsRegistry.isInsideVfs(start)) return
        val candidates = mutableListOf<Path>()
        Files.walkFileTree(start, object : SimpleFileVisitor<Path>() {
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (isCancelled()) return FileVisitResult.TERMINATE
                waitWhilePaused(isCancelled)
                if (!isFolder(file, attrs) && !isBinaryByName(file) && matchMetadata(file, attrs, nameMatcher) != null) {
                    candidates.add(file)
                }
                return FileVisitResult.CONTINUE
            }

            override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult = FileVisitResult.CONTINUE
        })
        if (isCancelled()) return
        OpenVfsRegistry.materializeAllIfNeeded(candidates)
    }

    private fun matchMetadata(
        path: Path,
        attrs: BasicFileAttributes,
        nameMatcher: ((String) -> Boolean)?,
    ): MetadataMatch? {
        val name = path.fileName?.toString() ?: return null

        when (criteria.resultKind) {
            ResultKind.FILES -> if (isFolder(path, attrs)) return null
            ResultKind.DIRS -> if (!isFolder(path, attrs)) return null
            ResultKind.ALL -> Unit
        }

        // walkFileTree doesn't follow links, so a symlink arrives with NOFOLLOW attrs
        // (isSymbolicLink true). A link is broken when following it can't find the target.
        val isLink = attrs.isSymbolicLink
        when (criteria.symlinkFilter) {
            SymlinkSearchFilter.ONLY -> if (!isLink) return null
            SymlinkSearchFilter.EXCLUDE -> if (isLink) return null
            SymlinkSearchFilter.ANY -> Unit
        }

        if (nameMatcher != null && !nameMatcher(name)) return null

        if (criteria.sizeFilter != null) {
            if (isFolder(path, attrs)) return null
            if (!matchesSize(attrs.size(), criteria.sizeFilter)) return null
        }

        if (criteria.creationDateFilter != null) {
            if (!matchesDate(attrs.creationTime().toMillis(), criteria.creationDateFilter)) return null
        }

        if (criteria.modificationDateFilter != null) {
            if (!matchesDate(attrs.lastModifiedTime().toMillis(), criteria.modificationDateFilter)) return null
        }

        val owner = if (criteria.ownerPattern != null) ownerReader(path) else ""
        val group = if (criteria.groupPattern != null && !isWindows) groupReader(path) else ""

        if (criteria.ownerPattern != null) {
            if (!owner.contains(criteria.ownerPattern, ignoreCase = true)) return null
        }
        if (criteria.groupPattern != null) {
            if (!group.contains(criteria.groupPattern, ignoreCase = true)) return null
        }

        if (criteria.permissionsFilter != null) {
            val flags = permissionsFlagReader(path)
            if (!matchesPermissions(flags, criteria.permissionsFilter)) return null
        }

        return MetadataMatch(owner, group)
    }

    private fun checkAndReport(
        path: Path,
        attrs: BasicFileAttributes,
        nameMatcher: ((String) -> Boolean)?,
        onResult: (FileEntry) -> Unit,
        isCancelled: () -> Boolean,
    ) {
        val name = path.fileName?.toString() ?: return
        val match = matchMetadata(path, attrs, nameMatcher) ?: return
        val owner = match.owner
        val group = match.group
        val isLink = attrs.isSymbolicLink

        if (criteria.contentPattern != null) {
            if (isFolder(path, attrs)) return
            if (!matchesContent(path, criteria.contentPattern, criteria.contentCaseSensitive, isCancelled)) return
        }

        val permissions = readPermissions(path)
        val brokenLink = isLink && !Files.exists(path)
        val linkTarget = if (isLink) {
            try { Files.readSymbolicLink(path).toString() } catch (_: Exception) { null }
        } else {
            null
        }
        val entry = FileEntry(
            name = name,
            path = path,
            isDirectory = isFolder(path, attrs),
            size = attrs.size(),
            creationTime = attrs.creationTime(),
            lastModified = attrs.lastModifiedTime(),
            owner = owner,
            group = group,
            permissions = permissions,
            isSymbolicLink = isLink,
            isBrokenSymlink = brokenLink,
            linkTarget = linkTarget,
            isNamedPipe = !isWindows && !isLink && attrs.isOther && isNamedPipe(path),
        )
        onResult(entry)
    }

    private fun matchesSize(size: Long, filter: SizeFilter): Boolean {
        return when (filter.mode) {
            SizeFilterMode.MORE_THAN -> size > filter.sizeBytes
            SizeFilterMode.LESS_THAN -> size < filter.sizeBytes
            SizeFilterMode.APPROX_EQUAL -> {
                val tolerance = (filter.sizeBytes * 0.1).toLong().coerceAtLeast(1)
                abs(size - filter.sizeBytes) <= tolerance
            }
            SizeFilterMode.IN_BETWEEN -> {
                val low = minOf(filter.sizeBytes, filter.sizeBytes2 ?: filter.sizeBytes)
                val high = maxOf(filter.sizeBytes, filter.sizeBytes2 ?: filter.sizeBytes)
                size in low..high
            }
        }
    }

    private fun matchesDate(millis: Long, filter: DateFilter): Boolean {
        return when (filter.mode) {
            DateFilterMode.EARLIER -> millis < filter.startMillis
            DateFilterMode.LATER -> millis > filter.endMillis
            DateFilterMode.APPROX_EQUAL -> millis in filter.startMillis..filter.endMillis
            DateFilterMode.IN_BETWEEN -> {
                val low = minOf(filter.startMillis, filter.startMillis2 ?: filter.startMillis)
                val high = maxOf(filter.endMillis, filter.endMillis2 ?: filter.endMillis)
                millis in low..high
            }
        }
    }

    // Skip files the IDE classifies as binary up front: cheaper and more accurate than
    // inferring it from a UTF-8 decode failure (which both over-skips valid non-UTF-8 text
    // and needlessly scans UTF-8-clean binaries). Guarded so headless callers without the
    // platform application fall back to the decode-based heuristic in matchesContent.
    private fun isBinaryByName(path: Path): Boolean = runCatching {
        val name = path.fileName?.toString() ?: return@runCatching false
        val type = FileTypeManager.getInstance().getFileTypeByFileName(name)
        type.isBinary && type !== UnknownFileType.INSTANCE
    }.getOrDefault(false)

    private fun matchesContent(path: Path, pattern: String, caseSensitive: Boolean, isCancelled: () -> Boolean): Boolean {
        // Stream the bytes from the source VFS if [path] points at a lazy-VFS stub;
        // harmless no-op for regular files and the other VFS implementations that extract
        // eagerly.
        OpenVfsRegistry.materializeIfNeeded(path)
        if (isBinaryByName(path) || isPipeOrDevice(path)) return false
        return try {
            val charset = sniffTextCharset(path) ?: return false
            try {
                Files.newBufferedReader(path, charset).use { anyLineContains(it, pattern, caseSensitive, isCancelled) }
            } catch (_: MalformedInputException) {
                InputStreamReader(Files.newInputStream(path), fallbackCharset).buffered().use {
                    anyLineContains(it, pattern, caseSensitive, isCancelled)
                }
            }
        } catch (_: IOException) {
            false
        }
    }

    private fun anyLineContains(reader: java.io.Reader, pattern: String, caseSensitive: Boolean, isCancelled: () -> Boolean): Boolean {
        val buffer = CharArray(SCAN_CHARS)
        val carried = (pattern.length - 1).coerceAtLeast(0)
        val window = StringBuilder()
        while (true) {
            if (isCancelled()) return false
            waitWhilePaused(isCancelled)
            val read = reader.read(buffer)
            if (read < 0) return false
            window.append(buffer, 0, read)
            if (window.contains(pattern, ignoreCase = !caseSensitive)) return true
            if (window.length > carried) window.delete(0, window.length - carried)
        }
    }

    private fun sniffTextCharset(path: Path): Charset? {
        val head = Files.newInputStream(path).use { it.readNBytes(SNIFF_BYTES) }
        if (head.size >= 2) {
            val first = head[0].toInt() and 0xFF
            val second = head[1].toInt() and 0xFF
            if ((first == 0xFE && second == 0xFF) || (first == 0xFF && second == 0xFE)) return Charsets.UTF_16
        }
        return if (head.any { it == 0.toByte() }) null else Charsets.UTF_8
    }

    private fun readPermissions(path: Path): String = readFilePermissions(path, isWindows)

    private fun matchesPermissions(fileFlags: Set<PermissionFlag>, filter: PermissionsFilter): Boolean {
        return when (filter.mode) {
            PermissionsFilterMode.EXACT_MATCH -> fileFlags == filter.flags
            PermissionsFilterMode.ALL_OF -> fileFlags.containsAll(filter.flags)
            PermissionsFilterMode.ANY_OF -> filter.flags.isEmpty() || filter.flags.any { it in fileFlags }
            PermissionsFilterMode.NONE_OF -> filter.flags.none { it in fileFlags }
        }
    }

    private fun waitWhilePaused(isCancelled: () -> Boolean) {
        while (paused && !isCancelled()) {
            LockSupport.parkNanos(10_000_000L) // 10ms
        }
    }

    private companion object {
        const val SCAN_CHARS = 64 * 1024
        const val SNIFF_BYTES = 8192

        val fallbackCharset: Charset = runCatching { Charset.forName(System.getProperty("native.encoding")) }
            .getOrNull()
            ?.takeIf { it != Charsets.UTF_8 }
            ?: Charsets.ISO_8859_1
    }
}

internal fun compileNameMatcher(criteria: FileSearchCriteria): ((String) -> Boolean)? = criteria.namePattern?.let { pattern ->
    when (criteria.namePatternMode) {
        NamePatternMode.GLOB -> {
            val regex = try {
                globToRegex(wrapAsSubstringGlobIfPlain(pattern), ignoreCase = !criteria.caseSensitive)
            } catch (e: Exception) {
                throw FileSearchService.InvalidPatternException("Invalid glob pattern: $pattern", e)
            }
            val fn: (String) -> Boolean = { name -> regex.matches(name) }
            fn
        }
        NamePatternMode.REGEXP -> {
            val options = if (criteria.caseSensitive) emptySet() else setOf(RegexOption.IGNORE_CASE)
            val re = try {
                pattern.toRegex(options)
            } catch (e: Exception) {
                throw FileSearchService.InvalidPatternException("Invalid regex pattern: $pattern", e)
            }
            val fn: (String) -> Boolean = { name -> re.containsMatchIn(name) }
            fn
        }
    }
}
