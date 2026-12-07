package io.github.jhspetersson.turtlecommander.vfs

import com.intellij.openapi.diagnostic.thisLogger
import io.github.jhspetersson.turtlecommander.util.formatPosixMode
import org.apache.commons.compress.archivers.sevenz.SevenZArchiveEntry
import org.apache.commons.compress.archivers.sevenz.SevenZFile
import org.apache.commons.compress.archivers.sevenz.SevenZOutputFile
import java.io.IOException
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.util.*

class SevenZipFileSystemProvider : VirtualFileSystemProvider {
    companion object {
        val ARCHIVE_EXTENSIONS = setOf("7z", "cb7")
    }

    override fun supportsExtension(ext: String): Boolean {
        return ext in ARCHIVE_EXTENSIONS
    }

    override fun create(archivePath: Path): VirtualFileSystem = create(archivePath, null)

    override fun create(archivePath: Path, openProgress: VfsOpenProgress?): VirtualFileSystem {
        return SevenZipVirtualFileSystem(archivePath, openProgress)
    }
}

class SevenZipVirtualFileSystem(
    override val archivePath: Path,
    openProgress: VfsOpenProgress? = null,
) : AbstractTempDirVirtualFileSystem("turtle-7z-", openProgress) {

    private class EntryMetadata(val windowsAttributes: Int?, val creationDate: Date?, val accessDate: Date?)

    private val entryMetadataByName = mutableMapOf<String, EntryMetadata>()

    private val recordedDirectoryTimes = mutableMapOf<String, Date>()

    init {
        openTempDir()
    }

    override fun extract(into: Path) {
        val progress = takeOpenProgress()
        try {
            extractWithCommonsCompress(into, progress)
        } catch (e: Exception) {
            // commons-compress can't decode multi-stream coders (BCJ2, certain
            // delta variants, some encrypted modes). Fall back to invoking the
            // user's installed 7-Zip CLI before giving up — it handles
            // everything 7-Zip itself can produce.
            if (looksLikeUnsupportedCoder(e)) {
                // Wipe whatever commons-compress wrote before falling back to the
                // system tool. openTempDir will clean up on a final throw, but the
                // retry happens inside extract() so we have to clear partial state
                // ourselves before the second attempt.
                into.toFile().deleteRecursively()
                Files.createDirectory(into)
                try {
                    System7z.extract(archivePath, into, progress)
                    return
                } catch (toolError: Exception) {
                    throw IOException(
                        "This 7z archive uses a coder commons-compress doesn't support " +
                            "(e.g. BCJ2). Tried system 7-Zip but: " +
                            (toolError.message ?: toolError::class.simpleName),
                        toolError,
                    )
                }
            }
            throw e
        }
    }

    private fun extractWithCommonsCompress(dir: Path, progress: VfsOpenProgress) {
        entryMetadataByName.clear()
        recordedDirectoryTimes.clear()
        SevenZFile.builder().setPath(archivePath).get().use { sevenZ ->
            var entry = sevenZ.nextEntry
            while (entry != null) {
                if (progress.isCancelled) break
                progress.onEntry(0, 0, entry.name)
                val entryPath = resolveEntryPath(dir, entry.name)
                if (entryPath == null) {
                    entry = sevenZ.nextEntry
                    continue
                }
                if (!entry.isDirectory && Files.exists(entryPath, LinkOption.NOFOLLOW_LINKS)) {
                    reportUnextractable(entry.name, IOException("the archive has more than one entry with this name"))
                    entry = sevenZ.nextEntry
                    continue
                }
                entryMetadataByName[normalizeRelativeName(dir, entryPath)] = EntryMetadata(
                    windowsAttributes = if (entry.hasWindowsAttributes) entry.windowsAttributes else null,
                    creationDate = if (entry.hasCreationDate) entry.creationDate else null,
                    accessDate = if (entry.hasAccessDate) entry.accessDate else null,
                )
                if (entry.isDirectory) {
                    if (entry.hasLastModifiedDate) {
                        recordedDirectoryTimes[normalizeRelativeName(dir, entryPath)] = entry.lastModifiedDate
                    }
                    Files.createDirectories(entryPath)
                } else {
                    Files.createDirectories(entryPath.parent)
                    Files.newOutputStream(entryPath).use { out ->
                        val buf = ByteArray(8192)
                        var len: Int
                        while (sevenZ.read(buf).also { len = it } != -1) {
                            out.write(buf, 0, len)
                        }
                    }
                }
                try {
                    if (entry.hasLastModifiedDate) {
                        Files.setLastModifiedTime(entryPath, FileTime.fromMillis(entry.lastModifiedDate.time))
                    }
                } catch (e: Exception) {
                    thisLogger().debug("Failed to set modified time for 7z entry: ${entry.name}", e)
                }
                entry = sevenZ.nextEntry
            }
        }
    }

    internal fun looksLikeUnsupportedCoder(e: Throwable): Boolean {
        var current: Throwable? = e
        while (current != null) {
            val msg = current.message.orEmpty()
            // Substrings come from commons-compress 1.28's SevenZFile / Coders error sites
            // — every one of these signals a decoder gap the system 7-Zip CLI can typically
            // bridge (BCJ2 stacks, missing XZ-for-Java, codecs not yet implemented, archives
            // using header features the library refuses).
            if ("Multi input/output stream coders" in msg ||
                "Unsupported compression method" in msg ||
                "BCJ filter" in msg ||
                "Alternative methods are unsupported" in msg ||
                "Additional streams unsupported" in msg
            ) return true
            current = current.cause
        }
        return false
    }

    override fun repack(from: Path) {
        repackAtomically(archivePath) { target ->
        SevenZOutputFile(target.toFile()).use { out ->
            // SevenZOutputFile duck-types as an OutputStream (write(int)/write(byte[])/
            // write(byte[],int,int)) but doesn't actually extend it, so we can't hand it
            // to Files.copy directly. A thin adapter lets us replace the hand-rolled 8KB
            // read/write loop with the JDK's tuned Files.copy → OutputStream path.
            val sink = object : OutputStream() {
                override fun write(b: Int) = out.write(b)
                override fun write(b: ByteArray, off: Int, len: Int) = out.write(b, off, len)
            }
            forEachArchiveEntry(from) { path, relativeName ->
                val attrs = Files.readAttributes(path, BasicFileAttributes::class.java)
                val entry = SevenZArchiveEntry().apply {
                    name = relativeName + if (attrs.isDirectory) "/" else ""
                    isDirectory = attrs.isDirectory
                    if (!attrs.isDirectory) size = attrs.size()
                    lastModifiedDate = recordedDirectoryTimes[relativeName]?.takeIf { attrs.isDirectory }
                        ?: Date(attrs.lastModifiedTime().toMillis())
                }
                applyRecordedMetadata(entry, relativeName)
                out.putArchiveEntry(entry)
                if (!attrs.isDirectory) {
                    Files.copy(path, sink)
                }
                out.closeArchiveEntry()
            }
        }
        }
    }

    override fun onRenamed(source: Path, target: Path) {
        val oldName = normalizeRelativeName(tempDir, source)
        val newName = normalizeRelativeName(tempDir, target)
        entryMetadataByName.renameEntryKeys(oldName, newName)
        recordedDirectoryTimes.renameEntryKeys(oldName, newName)
    }

    override fun recordedTime(path: Path): FileTime? =
        recordedDirectoryTimes[normalizeRelativeName(tempDir, path)]?.let { FileTime.fromMillis(it.time) }

    override fun entryMetadata(path: Path): ArchiveEntryMetadata? {
        val attributes = entryMetadataByName[normalizeRelativeName(tempDir, path)]?.windowsAttributes ?: return null
        if (attributes and UNIX_EXTENSION == 0) return null
        return ArchiveEntryMetadata(owner = "", group = "", permissions = formatPosixMode((attributes ushr 16) and 0xFFF))
    }

    private fun applyRecordedMetadata(entry: SevenZArchiveEntry, relativeName: String) {
        val recorded = entryMetadataByName[relativeName] ?: return
        recorded.windowsAttributes?.let {
            entry.hasWindowsAttributes = true
            entry.windowsAttributes = it
        }
        recorded.creationDate?.let {
            entry.hasCreationDate = true
            entry.creationDate = it
        }
        recorded.accessDate?.let {
            entry.hasAccessDate = true
            entry.accessDate = it
        }
    }

    private fun normalizeRelativeName(base: Path, path: Path): String =
        base.relativize(path).toString().replace('\\', '/')

    private companion object {
        const val UNIX_EXTENSION = 0x8000
    }
}
