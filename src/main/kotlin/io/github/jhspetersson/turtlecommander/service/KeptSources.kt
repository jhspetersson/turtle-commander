package io.github.jhspetersson.turtlecommander.service

import io.github.jhspetersson.turtlecommander.util.deleteIfExistsClearingReadOnly
import io.github.jhspetersson.turtlecommander.vfs.OpenVfsRegistry
import io.github.jhspetersson.turtlecommander.vfs.VirtualFileSystem
import java.io.IOException
import java.nio.file.DirectoryNotEmptyException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime

class KeptSources(private val archive: VirtualFileSystem) {

    private class Copied(
        val source: Path,
        val target: String,
        val replacedAnEntry: Boolean,
        val backup: Path?,
        val size: Long,
        val modified: FileTime,
    )

    private class Emptied(val source: Path, val target: String)

    private val files = mutableListOf<Copied>()
    private val emptiedDirectories = mutableListOf<Emptied>()
    private val createdDirectories = mutableListOf<String>()

    private fun nameOf(target: Path): String = archive.root.relativize(target).toString()

    private fun inArchive(name: String): Path = if (name.isEmpty()) archive.root else archive.root.resolve(name)

    val isEmpty: Boolean get() = files.isEmpty() && emptiedDirectories.isEmpty()

    fun keeps(source: Path): Boolean = runCatching { !archive.owns(source) }.getOrDefault(true)

    fun backUp(target: Path): Path? {
        if (!Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) return null
        OpenVfsRegistry.materializeIfNeeded(target)
        val backup = Files.createTempFile("turtle-replaced-", ".tmp")
        try {
            Files.copy(target, backup, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES)
        } catch (e: Exception) {
            runCatching { Files.deleteIfExists(backup) }
            throw e
        }
        return backup
    }

    fun copied(source: Path, target: Path, replacedAnEntry: Boolean, backup: Path?, sourceBefore: BasicFileAttributes) {
        files.add(Copied(source, nameOf(target), replacedAnEntry, backup, sourceBefore.size(), sourceBefore.lastModifiedTime()))
    }

    fun discard(backup: Path?) {
        if (backup != null) runCatching { Files.deleteIfExists(backup) }
    }

    fun emptied(source: Path, target: Path) {
        emptiedDirectories.add(Emptied(source, nameOf(target)))
    }

    fun created(directory: Path) {
        createdDirectories.add(nameOf(directory))
    }

    fun removeSources(): List<Pair<Path, Exception>> {
        val left = mutableListOf<Pair<Path, Exception>>()
        val lastCopies = HashMap<String, Copied>()
        for (file in files) lastCopies[file.target] = file
        for (file in files) {
            discard(file.backup)
            try {
                if (lastCopies[file.target] !== file) {
                    throw IOException("another moved file took its name in the archive")
                }
                if (changedSinceCopied(file)) {
                    throw IOException("it changed while the archive was being saved")
                }
                deleteIfExistsClearingReadOnly(file.source)
            } catch (e: Exception) {
                left.add(file.source to e)
            }
        }
        for (directory in emptiedDirectories.sortedByDescending { it.source.nameCount }) {
            try {
                if (!Files.isDirectory(directory.source, LinkOption.NOFOLLOW_LINKS)) continue
                if (!archive.storesEmptyDirectories && holdsNoFile(inArchive(directory.target)) && isEmpty(directory.source)) {
                    throw IOException("the archive cannot store an empty folder")
                }
                deleteIfExistsClearingReadOnly(directory.source)
            } catch (_: DirectoryNotEmptyException) {
            } catch (e: Exception) {
                left.add(directory.source to e)
            }
        }
        return left
    }

    private fun changedSinceCopied(file: Copied): Boolean {
        val now = try {
            Files.readAttributes(file.source, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        } catch (_: java.nio.file.NoSuchFileException) {
            return false
        }
        return now.size() != file.size || now.lastModifiedTime() != file.modified
    }

    private fun holdsNoFile(directory: Path): Boolean = runCatching {
        Files.walk(directory).use { stream -> stream.noneMatch { !Files.isDirectory(it, LinkOption.NOFOLLOW_LINKS) } }
    }.getOrDefault(false)

    private fun isEmpty(directory: Path): Boolean = runCatching {
        Files.newDirectoryStream(directory).use { !it.iterator().hasNext() }
    }.getOrDefault(false)

    fun removeCopies() {
        val firstCopies = LinkedHashMap<String, Copied>()
        for (file in files) firstCopies.putIfAbsent(file.target, file)
        for (file in firstCopies.values) {
            runCatching {
                val target = inArchive(file.target)
                if (!file.replacedAnEntry) {
                    deleteIfExistsClearingReadOnly(target)
                } else if (file.backup != null) {
                    copyPreservingAttributes(file.backup, target, replaceExisting = true)
                }
            }
        }
        for (file in files) discard(file.backup)
        for (directory in createdDirectories.map { inArchive(it) }.sortedByDescending { it.nameCount }) {
            runCatching {
                if (Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) Files.deleteIfExists(directory)
            }
        }
    }
}
