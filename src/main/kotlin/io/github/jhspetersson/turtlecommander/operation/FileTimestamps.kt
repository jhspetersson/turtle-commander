package io.github.jhspetersson.turtlecommander.operation

import java.io.IOException
import java.nio.file.FileSystems
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributeView
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.time.format.ResolverStyle

internal data class FileTimestamps(
    val created: FileTime? = null,
    val modified: FileTime? = null,
    val accessed: FileTime? = null,
) {
    val isEmpty: Boolean get() = created == null && modified == null && accessed == null
}

internal data class TimestampRequest(val change: FileTimestamps, val includeContents: Boolean)

internal object FileTimestampsOperation {

    const val PATTERN = "YYYY-MM-DD HH:MM:SS"

    private val format = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss").withResolverStyle(ResolverStyle.STRICT)

    fun format(time: FileTime, zone: ZoneId = ZoneId.systemDefault()): String =
        format.format(time.toInstant().atZone(zone))

    fun parse(text: String, zone: ZoneId = ZoneId.systemDefault()): FileTime? =
        try {
            FileTime.from(LocalDateTime.parse(text.trim(), format).atZone(zone).toInstant())
        } catch (_: DateTimeParseException) {
            null
        }

    fun creationTimeEditable(path: Path, osName: String = System.getProperty("os.name")): Boolean {
        if (path.fileSystem != FileSystems.getDefault()) return false
        val os = osName.lowercase()
        return os.contains("win") || os.contains("mac")
    }

    fun read(path: Path): FileTimestamps {
        val attrs = Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        return FileTimestamps(attrs.creationTime(), attrs.lastModifiedTime(), attrs.lastAccessTime())
    }

    fun apply(path: Path, change: FileTimestamps) {
        Files.getFileAttributeView(path, BasicFileAttributeView::class.java, LinkOption.NOFOLLOW_LINKS)
            .setTimes(change.modified, change.accessed, change.created)
    }

    fun targets(
        roots: List<Path>,
        includeContents: Boolean,
        includeDirectories: Boolean = true,
        onError: (Path, Exception) -> Unit = { _, _ -> },
    ): List<Path> {
        val found = LinkedHashSet<Path>()
        for (root in roots) {
            val attrs = try {
                Files.readAttributes(root, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            } catch (e: IOException) {
                onError(root, e)
                continue
            }
            val traversable = attrs.isDirectory && !attrs.isOther
            if (!attrs.isDirectory) {
                found.add(root)
                continue
            }
            if (!includeContents || !traversable) {
                if (includeDirectories) found.add(root)
                continue
            }
            Files.walkFileTree(root, object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(dir: Path, dirAttrs: BasicFileAttributes): FileVisitResult {
                    if (dir != root && dirAttrs.isOther) {
                        if (includeDirectories) found.add(dir)
                        return FileVisitResult.SKIP_SUBTREE
                    }
                    return FileVisitResult.CONTINUE
                }

                override fun visitFile(file: Path, fileAttrs: BasicFileAttributes): FileVisitResult {
                    found.add(file)
                    return FileVisitResult.CONTINUE
                }

                override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult {
                    onError(file, exc)
                    return FileVisitResult.CONTINUE
                }

                override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                    if (exc != null) onError(dir, exc)
                    if (includeDirectories) found.add(dir)
                    return FileVisitResult.CONTINUE
                }
            })
        }
        return found.toList()
    }

    fun applyAll(
        targets: List<Path>,
        change: FileTimestamps,
        isCancelled: () -> Boolean = { false },
        onError: (Path, Exception) -> Unit,
    ): Int {
        var changed = 0
        for (target in targets) {
            if (isCancelled()) break
            try {
                apply(target, change)
                changed++
            } catch (e: IOException) {
                onError(target, e)
            }
        }
        return changed
    }
}
