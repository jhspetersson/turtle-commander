package io.github.jhspetersson.turtlecommander.vfs

import com.intellij.openapi.diagnostic.thisLogger
import io.github.jhspetersson.turtlecommander.model.FileEntry
import io.github.jhspetersson.turtlecommander.util.formatPosixMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry
import org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream
import org.apache.commons.compress.archivers.zip.ZipFile
import java.io.IOException
import java.io.OutputStream
import java.nio.charset.Charset
import java.nio.file.FileAlreadyExistsException
import java.nio.file.FileSystem
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.util.concurrent.ConcurrentHashMap

class ZipFileSystemProvider : VirtualFileSystemProvider {
    companion object {
        val ARCHIVE_EXTENSIONS = setOf(
            // Plain ZIP and Java/Android variants
            "zip", "jar", "war", "ear", "apk", "aar", "aab", "xapk", "apks", "apkm", "apkg",
            // iOS app packages (plain ZIPs with a Payload/ directory)
            "ipa",
            // Windows app packages (OPC ZIPs; bundles nest the per-arch packages)
            "appx", "appxbundle", "msix", "msixbundle",
            // Microsoft Office Open XML (incl. macro-enabled / template / Visio variants)
            "docx", "docm", "dotx", "dotm",
            "xlsx", "xlsm", "xltx", "xltm", "xlsb", "xlam",
            "pptx", "pptm", "potx", "potm", "ppsx", "ppsm", "ppam",
            "vsdx", "vsdm", "vstx", "vstm", "thmx",
            // XPS / OpenXPS documents (OPC ZIPs)
            "xps", "oxps",
            // OpenDocument (documents + templates)
            "odt", "ods", "odp", "odg", "odf", "odb", "odc", "odm",
            "ott", "ots", "otp", "otg",
            // eBooks / comics
            "epub", "cbz",
            // NuGet
            "nupkg",
            // Firefox / Mozilla browser extensions (plain ZIPs)
            "xpi",
            // VS Code / Visual Studio extensions (plain ZIPs)
            "vsix",
            // Quake 3 / Doom 3 (id Tech 3/4) game data (plain ZIPs)
            "pk3", "pk4",
            // Python wheels (PEP 427) and legacy setuptools eggs
            "whl", "egg",
            // Google Earth KML (zipped KML + assets)
            "kmz",
            // Universal Scene Description (Pixar USD / Apple AR Quick Look, uncompressed ZIP)
            "usdz",
            // LibreOffice / OpenOffice extensions (plain ZIPs)
            "oxt",
        )
    }

    override fun supportsExtension(ext: String): Boolean {
        return ext in ARCHIVE_EXTENSIONS
    }

    override fun create(archivePath: Path): VirtualFileSystem = create(archivePath, null)

    override fun create(archivePath: Path, openProgress: VfsOpenProgress?): VirtualFileSystem {
        val scan = ZipScan.of(archivePath)
        if (scan?.hasUnixSymlinks == true) return ZipExtractVirtualFileSystem(archivePath, openProgress)
        return try {
            ZipVirtualFileSystem(archivePath, scan?.metadata)
        } catch (_: Exception) {
            // Java ZipFileSystem rejects some valid ZIPs (invalid CEN header, etc.)
            // Fall back to Commons Compress extraction
            ZipExtractVirtualFileSystem(archivePath, openProgress)
        }
    }
}

internal class ZipScan(val hasUnixSymlinks: Boolean, val metadata: Map<String, ArchiveEntryMetadata>) {
    companion object {
        fun of(archivePath: Path): ZipScan? = runCatching {
            ZipFile.builder().setPath(archivePath).get().use { zip ->
                var hasUnixSymlinks = false
                val metadata = HashMap<String, ArchiveEntryMetadata>()
                val entries = zip.entries
                while (entries.hasMoreElements()) {
                    val entry = entries.nextElement()
                    if (entry.isUnixSymlink) hasUnixSymlinks = true
                    val mode = entry.unixMode
                    if (mode == 0) continue
                    val name = entry.name.trimEnd('/')
                    if (name.isNotEmpty()) metadata[name] = ArchiveEntryMetadata(permissions = formatPosixMode(mode))
                }
                ZipScan(hasUnixSymlinks, metadata)
            }
        }.getOrNull()
    }
}

class ZipVirtualFileSystem(
    override val archivePath: Path,
    initialMetadata: Map<String, ArchiveEntryMetadata>? = null,
) : VirtualFileSystem {
    private var fileSystem: FileSystem = openZipFs()

    /**
     * Unix permission strings parsed from the ZIP central directory, keyed by entry name (no
     * trailing slash). Java's [FileSystem] doesn't expose the stored Unix mode by default, so
     * we read it once with Commons Compress and cache it; lazily, because most browsing never
     * touches permissions and a fat JAR's central directory is large. Invalidated whenever the
     * archive is rewritten ([flush]) or an entry is renamed. ZIP stores no owner/group names,
     * so only [ArchiveEntryMetadata.permissions] is populated.
     */
    private var metadataCache: Map<String, ArchiveEntryMetadata>? = initialMetadata

    init {
        OpenVfsRegistry.registerReopening(this)
    }

    override val root: Path get() = fileSystem.getPath("/")

    override val isReadOnly: Boolean get() = fileSystem.isReadOnly

    private fun openZipFs(): FileSystem {
        return FileSystems.newFileSystem(archivePath, mapOf<String, Any>("create" to "false"))
    }

    override fun isRoot(path: Path): Boolean {
        val pathStr = path.toString()
        return pathStr == "/" || pathStr.isEmpty()
    }

    override fun getPath(relativePath: String): Path {
        return fileSystem.getPath(relativePath)
    }

    override fun owns(path: Path): Boolean {
        val other = path.fileSystem
        if (other !== fileSystem) {
            if (other.provider() !== fileSystem.provider() || other.toString() != fileSystem.toString()) return false
        }
        return path.normalize().startsWith(root.normalize())
    }

    override suspend fun listFiles(directory: Path): List<FileEntry> = withContext(Dispatchers.IO) {
        val result = mutableListOf<FileEntry>()

        if (!isRoot(directory)) {
            result.add(parentEntry(directory.parent ?: root))
        } else {
            result.add(parentEntry(archivePath.parent ?: archivePath))
        }

        result.addAll(readDirectoryEntries(directory) { entryMetadata(it) })

        result
    }

    override fun entryMetadata(path: Path): ArchiveEntryMetadata? {
        val key = path.toString().trim('/')
        if (key.isEmpty()) return null
        return metadata()[key]
    }

    private fun metadata(): Map<String, ArchiveEntryMetadata> =
        metadataCache ?: buildMetadata().also { metadataCache = it }

    private fun buildMetadata(): Map<String, ArchiveEntryMetadata> =
        ZipScan.of(archivePath)?.metadata ?: emptyMap()

    override suspend fun renameFile(source: Path, newName: String): Path = withContext(Dispatchers.IO) {
        val oldParent = source.parent ?: fileSystem.getPath("/")
        val target = oldParent.resolve(newName)
        // Pre-check: Files.move on the zip filesystem throws FileAlreadyExistsException
        // if the target exists, which surfaces as a bare class name in the UI. Detect
        // the collision here so we can produce a descriptive error instead.
        if (target != source && Files.exists(target)) {
            throw FileAlreadyExistsException("Cannot rename to \"$newName\": entry already exists in archive")
        }
        val relativePath = if (oldParent == fileSystem.getPath("/")) "" else fileSystem.getPath("/").relativize(oldParent).toString()
        if (Files.isDirectory(source)) moveTree(source, target) else Files.move(source, target)
        metadataCache = null
        synchronized(this) {
            fileSystem.close()
            fileSystem = openZipFs()
        }
        val newParent = if (relativePath.isEmpty()) fileSystem.getPath("/") else fileSystem.getPath("/", relativePath)
        newParent.resolve(newName)
    }

    override fun moveEntry(source: Path, target: Path) {
        if (Files.isDirectory(source)) moveTree(source, target) else Files.move(source, target)
        metadataCache = null
    }

    private fun moveTree(source: Path, target: Path) {
        Files.createDirectories(target)
        val children = Files.newDirectoryStream(source).use { it.toList() }
        for (child in children) {
            val destination = target.resolve(child.fileName.toString())
            if (Files.isDirectory(child)) moveTree(child, destination) else Files.move(child, destination)
        }
        Files.deleteIfExists(source)
    }

    @Synchronized
    override fun flush() {
        metadataCache = null
        try {
            fileSystem.close()
        } finally {
            fileSystem = openZipFs()
        }
    }

    @Synchronized
    override fun close() {
        OpenVfsRegistry.unregisterReopening(this)
        try {
            fileSystem.close()
        } catch (e: Exception) {
            thisLogger().debug("Failed to close zip filesystem for $archivePath: ${e.message}")
        }
    }
}

/**
 * Fallback ZIP VFS using Apache Commons Compress for ZIP files that Java's
 * built-in ZipFileSystem rejects (e.g. "Invalid CEN header").
 *
 * Like [IsoVirtualFileSystem], content is materialised lazily: at open time only the
 * directory structure is written to the temp dir, with each file represented by a sparse
 * stub of the correct size and timestamp. Actual bytes are streamed from the archive only
 * when something reads them — via [OpenVfsRegistry.materializeIfNeeded] from the file-open,
 * copy, hash, and content-search code paths. Unlike the ISO this VFS is writable, which
 * adds one rule: [repack] must materialise every remaining stub first, because the source
 * archive (the stubs' only backing store) is overwritten right after.
 */
class ZipExtractVirtualFileSystem(
    override val archivePath: Path,
    openProgress: VfsOpenProgress? = null,
    private val repackOutput: (Path) -> OutputStream = { Files.newOutputStream(it) },
) : AbstractTempDirVirtualFileSystem("turtle-zip-", openProgress) {

    /**
     * The archive entry backing a still-unmaterialised stub, plus the stub's size and
     * mtime as created. The metadata serves two purposes: [materialize] gives the
     * materialised file the stub's exact mtime (so materialisation never flips the
     * dirty-tracking fingerprint in the base class), and it detects a stub that was
     * overwritten or deleted by an external write (copy-into-archive replacing an entry)
     * — in that case the user's content wins and the pending record is just dropped.
     */
    private class PendingEntry(
        val entry: ZipArchiveEntry,
        val stubSize: Long,
        val stubMtime: FileTime,
    )

    /**
     * Map from stub path (normalised) to its pending record. Populated during [extract]
     * and drained by [materialize]; once a path is gone from the map the stub holds real
     * (or user-written) content and further [materialize] calls for it are no-ops.
     * Concurrent because content search and parallel hash actions can race.
     */
    private val pendingEntries = ConcurrentHashMap<Path, PendingEntry>()

    /**
     * Unix mode parsed from each ZIP entry's external attributes during [extract], keyed by
     * relative name in the temp dir. Surfaced in listings (and to colorization rules) because
     * the extracted stub only carries the host umask, and re-applied by [repack] so editing one
     * entry never strips the mode bits of every other. ZIP records no owner/group names, so
     * only [ArchiveEntryMetadata.permissions] is populated.
     */
    private val entryUnixModeByName = ConcurrentHashMap<String, Int>()

    private val recordedDirectoryTimes = ConcurrentHashMap<String, Long>()

    /**
     * Kept open for the VFS lifetime so [materialize] can stream individual entries without
     * re-parsing the central directory on every call. Re-created by [extract] (which runs
     * again on every flush) and closed in [close] — and in [repack], before the archive is
     * rewritten underneath it.
     */
    private var zipReader: ZipFile? = null

    private var nameCharset: Charset = Charsets.UTF_8

    init {
        openTempDir()
    }

    override fun extract(into: Path) {
        val progress = takeOpenProgress()
        // flush() re-extracts into a fresh temp dir: drop the reader and the stub
        // bookkeeping of the previous round first.
        closeReader()
        pendingEntries.clear()
        entryUnixModeByName.clear()
        recordedDirectoryTimes.clear()
        val zip = openReader()
        try {
            // Iterating the (already in-memory) central directory twice is cheaper than
            // zip.entries.toList() just to know the total for the progress fraction —
            // fat JARs can contain millions of entries.
            var total = 0
            val counter = zip.entries
            while (counter.hasMoreElements()) {
                counter.nextElement()
                total++
            }
            val iter = zip.entries
            var index = 0
            while (iter.hasMoreElements()) {
                val entry = iter.nextElement()
                if (progress.isCancelled) break
                index++
                progress.onEntry(index, total, entry.name)
                val entryPath = resolveEntryPath(into, entry.name) ?: continue
                val mode = entry.unixMode
                if (mode != 0) {
                    entryUnixModeByName[into.relativize(entryPath).toString().replace('\\', '/')] = mode
                }
                try {
                    if (entry.isDirectory) {
                        Files.createDirectories(entryPath)
                        if (entry.lastModifiedDate != null) {
                            recordedDirectoryTimes[into.relativize(entryPath).toString().replace('\\', '/')] =
                                entry.lastModifiedDate.time
                            Files.setLastModifiedTime(entryPath, FileTime.fromMillis(entry.lastModifiedDate.time))
                        }
                    } else {
                        Files.createDirectories(entryPath.parent)
                        createSparseStub(entryPath, entry.size)
                        if (entry.lastModifiedDate != null) {
                            Files.setLastModifiedTime(entryPath, FileTime.fromMillis(entry.lastModifiedDate.time))
                        }
                        pendingEntries[entryPath.normalize()] = PendingEntry(
                            entry,
                            stubSize = Files.size(entryPath),
                            stubMtime = Files.getLastModifiedTime(entryPath),
                        )
                    }
                } catch (e: Exception) {
                    reportUnextractable(entry.name, e)
                }
            }
        } catch (e: Exception) {
            runCatching { zip.close() }
            throw e
        }
        zipReader = zip
    }

    /**
     * Stream the actual bytes for [path] from the archive and replace its sparse stub.
     * A no-op if [path] isn't one of our entries or has already been materialised — and a
     * deliberate no-op (record dropped) when the stub was overwritten or deleted by an
     * external write, so a copy-into-archive or delete is never clobbered/resurrected by
     * a later materialisation. Synchronised so two consumers reading the same file
     * concurrently each get the full content rather than racing through `Files.copy`.
     */
    @Synchronized
    override fun materialize(path: Path) {
        val normalized = path.normalize()
        val pending = pendingEntries[normalized] ?: return
        val zip = zipReader ?: return
        val current = runCatching {
            Files.size(normalized) to Files.getLastModifiedTime(normalized)
        }.getOrNull()
        if (current == null || current.first != pending.stubSize || current.second != pending.stubMtime) {
            // Stub gone or replaced in place: whatever is (or isn't) there now is the
            // user's doing, not ours to overwrite.
            pendingEntries.remove(normalized)
            return
        }
        try {
            // Write into a sibling temp file then atomic-move, so a partial write never
            // leaves a half-streamed file at the canonical path.
            val tmp = MaterializingTemps.create(normalized.parent)
            try {
                zip.getInputStream(pending.entry).use { input ->
                    Files.copy(input, tmp, StandardCopyOption.REPLACE_EXISTING)
                }
                Files.setLastModifiedTime(tmp, pending.stubMtime)
                Files.move(tmp, normalized, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } finally {
                MaterializingTemps.discard(tmp)
            }
            // Exactly the stub's mtime, so materialisation is invisible to the base
            // class's dirty-tracking fingerprint.
            Files.setLastModifiedTime(normalized, pending.stubMtime)
            pendingEntries.remove(normalized)
        } catch (e: Exception) {
            thisLogger().warn("Failed to materialize zip entry $normalized: ${e.message}")
            throw e
        }
    }

    /**
     * [renameFile] in the base class moves the stub on disk; keep the pending map keyed
     * by the stub's new location so [materialize] (and the repack below) stream the bytes
     * to where the stub actually lives now.
     */
    @Synchronized
    override fun onContentReplaced(path: Path) {
        pendingEntries.keys.removeIf { it.startsWith(path) }
    }

    override fun onRenamed(source: Path, target: Path) {
        pendingEntries.remove(source.normalize())?.let { entry ->
            pendingEntries[target.normalize()] = entry
        }
        val oldName = tempDir.relativize(source).toString().replace('\\', '/')
        val newName = tempDir.relativize(target).toString().replace('\\', '/')
        entryUnixModeByName.renameEntryKeys(oldName, newName)
        recordedDirectoryTimes.renameEntryKeys(oldName, newName)
    }

    override fun recordedTime(path: Path): FileTime? =
        recordedDirectoryTimes[tempDir.relativize(path).joinToString("/")]?.let { FileTime.fromMillis(it) }

    override fun entryMetadata(path: Path): ArchiveEntryMetadata? =
        entryUnixModeByName[tempDir.relativize(path).toString().replace('\\', '/')]
            ?.let { ArchiveEntryMetadata(permissions = formatPosixMode(it)) }

    /**
     * Materialise every still-pending stub before [repack] overwrites the archive they
     * stream from. Any entry that cannot be read aborts the repack (see ARCHITECTURE.md §5.1).
     */
    @Synchronized
    private fun materializeAllForRepack() {
        for (path in pendingEntries.keys.toList()) {
            try {
                materialize(path)
            } catch (e: Exception) {
                val name = tempDir.relativize(path).toString().replace('\\', '/')
                throw IOException("Cannot repack ${archivePath.fileName}: entry '$name' could not be read: ${e.message ?: e.javaClass.simpleName}", e)
            }
        }
    }

    override fun repack(from: Path) {
        materializeAllForRepack()
        // Release the read handle: the atomic move below replaces the same file.
        closeReader()
        repackAtomically(archivePath) { target ->
            ZipArchiveOutputStream(CompressedStreams.bufferedOutput(repackOutput(target))).use { zip ->
                zip.setEncoding(nameCharset.name())
                zip.setFallbackToUTF8(true)
                forEachArchiveEntry(from) { path, relativeName ->
                    val attrs = Files.readAttributes(path, BasicFileAttributes::class.java)
                    val entryName = if (attrs.isDirectory) "$relativeName/" else relativeName
                    val entry = ZipArchiveEntry(entryName)
                    entry.time = recordedDirectoryTimes[relativeName]?.takeIf { attrs.isDirectory }
                        ?: attrs.lastModifiedTime().toMillis()
                    entryUnixModeByName[relativeName]?.let { entry.unixMode = it }
                    if (!attrs.isDirectory) {
                        entry.size = attrs.size()
                    }
                    zip.putArchiveEntry(entry)
                    if (!attrs.isDirectory) {
                        Files.copy(path, zip)
                    }
                    zip.closeArchiveEntry()
                }
            }
        }
    }

    private fun openReader(): ZipFile {
        val utf8 = ZipFile.builder().setPath(archivePath).get()
        if (!ZipNameCharset.needsFallback(utf8)) {
            nameCharset = Charsets.UTF_8
            return utf8
        }
        utf8.close()
        nameCharset = ZipNameCharset.fallback()
        return ZipFile.builder().setPath(archivePath).setCharset(nameCharset).get()
    }

    private fun closeReader() {
        try {
            zipReader?.close()
        } catch (e: Exception) {
            thisLogger().debug("Failed to close zip reader for $archivePath: ${e.message}")
        }
        zipReader = null
    }

    override fun close() {
        closeReader()
        pendingEntries.clear()
        super.close()
    }
}
