package io.github.jhspetersson.turtlecommander.service

import io.github.jhspetersson.turtlecommander.util.deleteIfExistsClearingReadOnly
import io.github.jhspetersson.turtlecommander.vfs.OpenVfsRegistry
import java.nio.file.DirectoryNotEmptyException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption

class KeptSources(private val keeps: (Path) -> Boolean) {

    private class Copied(val source: Path, val target: Path, val replacedAnEntry: Boolean, val backup: Path?)

    private val files = mutableListOf<Copied>()
    private val emptiedDirectories = mutableListOf<Path>()
    private val createdDirectories = mutableListOf<Path>()

    val isEmpty: Boolean get() = files.isEmpty() && emptiedDirectories.isEmpty()

    fun keeps(source: Path): Boolean = runCatching { keeps.invoke(source) }.getOrDefault(true)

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

    fun copied(source: Path, target: Path, replacedAnEntry: Boolean, backup: Path? = null) {
        files.add(Copied(source, target, replacedAnEntry, backup))
    }

    fun discard(backup: Path?) {
        if (backup != null) runCatching { Files.deleteIfExists(backup) }
    }

    fun emptied(directory: Path) {
        emptiedDirectories.add(directory)
    }

    fun created(directory: Path) {
        createdDirectories.add(directory)
    }

    fun removeSources(): List<Pair<Path, Exception>> {
        val failures = mutableListOf<Pair<Path, Exception>>()
        for (file in files) {
            discard(file.backup)
            try {
                deleteIfExistsClearingReadOnly(file.source)
            } catch (e: Exception) {
                failures.add(file.source to e)
            }
        }
        for (directory in emptiedDirectories.sortedByDescending { it.nameCount }) {
            try {
                if (Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) deleteIfExistsClearingReadOnly(directory)
            } catch (_: DirectoryNotEmptyException) {
            } catch (e: Exception) {
                failures.add(directory to e)
            }
        }
        return failures
    }

    fun removeCopies() {
        val firstCopies = LinkedHashMap<Path, Copied>()
        for (file in files) firstCopies.putIfAbsent(file.target, file)
        for (file in firstCopies.values) {
            runCatching {
                if (!file.replacedAnEntry) {
                    deleteIfExistsClearingReadOnly(file.target)
                } else if (file.backup != null) {
                    copyPreservingAttributes(file.backup, file.target, replaceExisting = true)
                }
            }
        }
        for (file in files) discard(file.backup)
        for (directory in createdDirectories.sortedByDescending { it.nameCount }) {
            runCatching {
                if (Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) Files.deleteIfExists(directory)
            }
        }
    }
}
