package io.github.jhspetersson.turtlecommander.vfs

import com.intellij.openapi.diagnostic.thisLogger
import io.github.jhspetersson.turtlecommander.util.formatPosixMode
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.util.*
import java.util.concurrent.ConcurrentHashMap

class TarFileSystemProvider : VirtualFileSystemProvider {
    companion object {
        val ARCHIVE_EXTENSIONS = setOf("tar", "cbt")
    }

    override fun supportsExtension(ext: String): Boolean {
        return ext in ARCHIVE_EXTENSIONS
    }

    override fun create(archivePath: Path): VirtualFileSystem = create(archivePath, null)

    override fun create(archivePath: Path, openProgress: VfsOpenProgress?): VirtualFileSystem {
        return TarVirtualFileSystem(
            archivePath,
            inputStreamFactory = { Files.newInputStream(it) },
            outputStreamFactory = { Files.newOutputStream(it) },
            openProgress = openProgress,
        )
    }
}

/**
 * VFS for tar archives (plain and, through the [inputStreamFactory]/[outputStreamFactory]
 * supplied by the Gz/Bz2/Xz providers, the compressed `.tar.gz` / `.tar.bz2` / `.tar.xz`
 * variants).
 *
 * Like [ZipExtractVirtualFileSystem], content materialises lazily: opening streams the
 * entry headers once and writes only sparse size-correct stubs; real bytes land on a stub
 * when something reads it. Tar has no random-access index, so a single [materialize]
 * re-streams the archive up to the entry (identified by its ordinal, which is immune to
 * duplicate names), while [materializeAll] fills any number of stubs in one pass — bulk
 * consumers (copy/move/extract/pack) go through it, and [repack] uses it to fill every
 * remaining stub before overwriting the archive. Symlinks and hard links are resolved eagerly at
 * open: they carry no body, and a hard link created against a stub inode would keep
 * pointing at the zeros after the target's atomic replacement.
 */
class TarVirtualFileSystem(
    override val archivePath: Path,
    private val inputStreamFactory: (Path) -> InputStream,
    private val outputStreamFactory: ((Path) -> OutputStream)? = null,
    openProgress: VfsOpenProgress? = null,
) : AbstractTempDirVirtualFileSystem("turtle-tar-", openProgress) {

    /**
     * Symlink entries that could not be materialized on the local filesystem (typically because
     * Windows requires SeCreateSymbolicLinkPrivilege). Keyed by the entry name inside the archive
     * so repack can re-emit them even though the extracted temp dir has nothing to walk.
     * Value is the stored linkName.
     */
    private val recorded = RecordedEntries<TarEntryMetadata>()

    override val unresolvedLinks: Map<String, String> get() = recorded.unresolvedSymlinks.toMap()

    /**
     * A still-unmaterialised stub: the ordinal of its entry in the archive stream plus the
     * stub's size and mtime as created. The metadata keeps materialisation invisible to the
     * base class's dirty-tracking fingerprint and detects stubs overwritten or deleted by
     * external writes — in that case the user's content wins and the record is dropped.
     */
    private class PendingEntry(
        val ordinal: Int,
        val stubSize: Long,
        val stubMtime: FileTime,
    )

    private val pendingEntries = ConcurrentHashMap<Path, PendingEntry>()

    private data class TarEntryMetadata(
        val mode: Int,
        val userName: String,
        val groupName: String,
        val userId: Long,
        val groupId: Long,
        val specialType: Byte? = null,
        val deviceMajor: Int = 0,
        val deviceMinor: Int = 0,
    )

    /**
     * Mode / owner / group recorded in the tar header for each entry, keyed by the entry's
     * relative name in the temp dir. Surfaced in listings (and to colorization rules) because
     * the extracted temp-dir copy itself only has the host umask, and re-applied by [repack]
     * so editing one file never strips the mode bits or ownership of every other entry.
     */
    init {
        openTempDir()
    }

    override fun extract(into: Path) {
        val progress = takeOpenProgress()
        recorded.clear()
        pendingEntries.clear()
        val pendingSymlinks = mutableListOf<PendingSymlink>()
        val pendingHardLinks = mutableListOf<PendingHardLink>()
        inputStreamFactory(archivePath).use { raw ->
            TarArchiveInputStream(raw).use { tar ->
                var ordinal = -1
                var entry = tar.nextEntry
                while (entry != null) {
                    ordinal++
                    if (progress.isCancelled) break
                    progress.onEntry(0, 0, entry.name)
                    val entryPath = resolveEntryPath(into, entry.name)
                    if (entryPath == null) {
                        entry = tar.nextEntry
                        continue
                    }
                    recorded.metadata[normalizeRelativeName(into, entryPath)] = TarEntryMetadata(
                        mode = entry.mode,
                        userName = entry.userName.orEmpty(),
                        groupName = entry.groupName.orEmpty(),
                        userId = entry.longUserId,
                        groupId = entry.longGroupId,
                        specialType = entry.linkFlag.takeIf { entry.isCharacterDevice || entry.isBlockDevice || entry.isFIFO },
                        deviceMajor = entry.devMajor,
                        deviceMinor = entry.devMinor,
                    )
                    if (entry.isSymbolicLink || entry.isDirectory) {
                        entry.lastModifiedDate?.let {
                            recorded.times[normalizeRelativeName(into, entryPath)] = FileTime.fromMillis(it.time)
                        }
                    }
                    try {
                        if (entry.isSymbolicLink) {
                            pendingSymlinks += PendingSymlink(
                                entryPath,
                                entry.linkName,
                                entry.lastModifiedDate?.let { FileTime.fromMillis(it.time) },
                            )
                        } else if (entry.isDirectory) {
                            Files.createDirectories(entryPath)
                            setEntryMtime(entryPath, entry)
                        } else if (entry.isLink) {
                            // Hard link: the target precedes the link in any well-formed tar,
                            // so it is already recorded; all targets are materialised in one pass
                            // after the walk and linked against the real inode. Resolve the target through resolveEntryPath so a
                            // malicious linkName like "/etc/passwd" or "../../secret" (which would
                            // otherwise hard-link/copy a host file into the archive) is rejected.
                            val linkTarget = resolveEntryPath(into, entry.linkName)
                            if (linkTarget == null) {
                                thisLogger().warn("Skipping tar hard link escaping the archive root: ${entry.name} -> ${entry.linkName}")
                            } else {
                                pendingHardLinks += PendingHardLink(entry.name, entryPath, linkTarget, entry)
                            }
                        } else {
                            Files.createDirectories(entryPath.parent)
                            if (pendingEntries.remove(entryPath.normalize()) != null) {
                                reportUnextractable(entry.name, IOException("the archive has more than one entry with this name"))
                                Files.delete(entryPath)
                            }
                            createSparseStub(entryPath, if (entry.isSparse) entry.realSize else entry.size)
                            setEntryMtime(entryPath, entry)
                            pendingEntries[entryPath.normalize()] = PendingEntry(
                                ordinal,
                                stubSize = Files.size(entryPath),
                                stubMtime = Files.getLastModifiedTime(entryPath),
                            )
                        }
                    } catch (e: Exception) {
                        reportUnextractable(entry.name, e)
                    }
                    entry = tar.nextEntry
                }
            }
        }
        if (!progress.isCancelled) createHardLinks(into, pendingHardLinks)
        createConfinedSymlinks(
            into,
            pendingSymlinks,
            onEscaped = {
                thisLogger().warn("Skipping tar symlink escaping the archive root: ${normalizeRelativeName(into, it.linkPath)} -> ${it.target}")
                recorded.unresolvedSymlinks[normalizeRelativeName(into, it.linkPath)] = it.target
            },
            onFailed = { recorded.unresolvedSymlinks[normalizeRelativeName(into, it.linkPath)] = it.target },
        )
    }

    private class PendingHardLink(
        val name: String,
        val linkPath: Path,
        val target: Path,
        val entry: TarArchiveEntry,
    )

    private fun createHardLinks(into: Path, links: List<PendingHardLink>) {
        if (links.isEmpty()) return
        fillPending(links.map { it.target }) { false }
        for (link in links) {
            try {
                if (pendingEntries.containsKey(link.target.normalize())) {
                    throw IOException("Hard link target could not be read: ${link.entry.linkName}")
                }
                link.linkPath.parent?.let { Files.createDirectories(it) }
                try {
                    Files.createLink(link.linkPath, link.target)
                    recorded.hardLinks.record(normalizeRelativeName(into, link.linkPath), normalizeRelativeName(into, link.target))
                } catch (_: Exception) {
                    if (Files.exists(link.target)) {
                        Files.copy(link.target, link.linkPath)
                    }
                }
                setEntryMtime(link.linkPath, link.entry)
            } catch (e: Exception) {
                reportUnextractable(link.name, e)
            }
        }
    }

    private fun setEntryMtime(path: Path, entry: TarArchiveEntry) {
        if (entry.lastModifiedDate != null) {
            setMtimeNoFollow(path, FileTime.fromMillis(entry.lastModifiedDate.time))
        }
    }

    /**
     * Stream the bytes for [path] by walking the archive up to the recorded ordinal and
     * replacing the sparse stub. A no-op if [path] isn't pending — and a deliberate no-op
     * (record dropped) when the stub was overwritten or deleted by an external write.
     * Tar has no index, so this costs one pass over the archive (decompressing it for the
     * `.tar.gz` family); anything touching many entries must use [materializeAll] instead.
     */
    @Synchronized
    override fun materialize(path: Path) {
        val byOrdinal = pendingOrdinals(listOf(path))
        if (byOrdinal.isEmpty()) return
        try {
            requireArchiveAsOpened()
            dropVanished(streamPending(byOrdinal) { pending, tar -> materializeFromCurrentEntry(pending, tar) })
        } catch (e: Exception) {
            thisLogger().warn("Failed to materialize tar entry ${path.normalize()}: ${e.message}")
            throw e
        }
    }

    /**
     * Fill every pending stub among [paths] in a single pass over the archive. Best-effort:
     * an entry whose bytes can't be copied — or every entry after the stream dies — stays
     * pending, so a later per-file [materialize] retries it and surfaces the error to that
     * file's caller.
     */
    override val prefersBulkMaterialization: Boolean get() = true

    @Synchronized
    override fun materializeAll(paths: Collection<Path>) {
        fillPending(paths) { false }?.let { throw it }
    }

    @Synchronized
    override fun materializeAllUnlessCancelled(paths: Collection<Path>, isCancelled: () -> Boolean) {
        fillPending(paths, isCancelled)
    }

    private fun fillPending(paths: Collection<Path>, isCancelled: () -> Boolean): IOException? {
        if (isCancelled()) return null
        val byOrdinal = pendingOrdinals(paths)
        if (byOrdinal.isEmpty()) return null
        var failure: IOException? = null
        try {
            requireArchiveAsOpened()
            val unreached = streamPending(byOrdinal, isCancelled) { path, tar ->
                try {
                    materializeFromCurrentEntry(path, tar, isCancelled)
                } catch (e: Exception) {
                    thisLogger().warn("Failed to materialize tar entry $path: ${e.message}")
                    if (failure == null) failure = IOException(readFailure(path, e), e)
                }
            }
            if (!isCancelled()) dropVanished(unreached)
        } catch (e: Exception) {
            thisLogger().warn("Bulk tar materialisation failed for $archivePath: ${e.message}")
            if (failure == null) failure = IOException(readFailure(null, e), e)
        }
        return failure
    }

    private fun readFailure(entry: Path?, cause: Exception): String {
        val detail = cause.message ?: cause.javaClass.simpleName
        val what = if (entry == null) "${archivePath.fileName}" else "'${normalizeRelativeName(tempDir, entry)}' in ${archivePath.fileName}"
        return "Cannot read $what: $detail"
    }

    private fun pendingOrdinals(paths: Collection<Path>): MutableMap<Int, Path> {
        val byOrdinal = HashMap<Int, Path>()
        for (path in paths) {
            if (pendingEntries.isEmpty()) break
            val normalized = path.normalize()
            val stub = if (pendingEntries.containsKey(normalized)) normalized else stubBehindLinks(normalized) ?: continue
            val pending = pendingEntries[stub] ?: continue
            byOrdinal[pending.ordinal] = stub
        }
        return byOrdinal
    }

    private fun stubBehindLinks(path: Path): Path? = runCatching {
        val realRoot = tempDir.toRealPath()
        val real = path.toRealPath()
        if (real.startsWith(realRoot)) tempDir.resolve(realRoot.relativize(real)).normalize() else null
    }.getOrNull()

    /**
     * One pass over the archive, handing each entry whose ordinal is in [byOrdinal] to
     * [body]. Returns the entries the stream never reached (the archive shrank underneath
     * us); the caller decides whether to drop their records or abort.
     */
    private fun streamPending(
        byOrdinal: MutableMap<Int, Path>,
        isCancelled: () -> Boolean = { false },
        body: (Path, TarArchiveInputStream) -> Unit,
    ): List<Path> {
        inputStreamFactory(archivePath).use { raw ->
            TarArchiveInputStream(raw).use { tar ->
                var ordinal = -1
                var entry = tar.nextEntry
                while (entry != null && byOrdinal.isNotEmpty() && !isCancelled()) {
                    ordinal++
                    byOrdinal.remove(ordinal)?.let { body(it, tar) }
                    if (!passRestOfEntry(tar, isCancelled)) break
                    entry = tar.nextEntry
                }
            }
        }
        return byOrdinal.values.toList()
    }

    private fun passRestOfEntry(tar: TarArchiveInputStream, isCancelled: () -> Boolean): Boolean {
        while (true) {
            if (isCancelled()) return false
            if (tar.skip(SKIP_STEP) <= 0L) return true
        }
    }

    private fun dropVanished(paths: List<Path>) {
        for (path in paths) {
            thisLogger().warn("Tar entry vanished from $archivePath, dropping stub: $path")
            pendingEntries.remove(path)
        }
    }

    /**
     * Copies the stream's current entry body onto [path]'s stub, with the same guards as
     * the zip implementation: skip (and drop) externally-modified stubs, write via a
     * sibling temp file + atomic move, and stamp the stub's exact mtime so materialisation
     * never flips the dirty-tracking fingerprint.
     */
    private fun copyUnlessCancelled(input: java.io.InputStream, target: Path, isCancelled: () -> Boolean): Boolean {
        Files.newOutputStream(target).use { output ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                if (isCancelled()) return false
                val read = input.read(buffer)
                if (read < 0) return true
                output.write(buffer, 0, read)
            }
        }
    }

    private fun materializeFromCurrentEntry(path: Path, tar: TarArchiveInputStream, isCancelled: () -> Boolean = { false }) {
        val pending = pendingEntries[path] ?: return
        val current = runCatching {
            Files.size(path) to Files.getLastModifiedTime(path)
        }.getOrNull()
        if (current == null || current.first != pending.stubSize || current.second != pending.stubMtime) {
            pendingEntries.remove(path)
            return
        }
        val tmp = MaterializingTemps.create(path.parent)
        try {
            if (!copyUnlessCancelled(tar, tmp, isCancelled)) return
            Files.setLastModifiedTime(tmp, pending.stubMtime)
            Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } finally {
            MaterializingTemps.discard(tmp)
        }
        Files.setLastModifiedTime(path, pending.stubMtime)
        pendingEntries.remove(path)
    }

    /**
     * [renameFile] in the base class moves the stub on disk; keep the pending map keyed
     * by the stub's new location so [materialize] (and the repack below) stream the bytes
     * to where the stub actually lives now.
     */
    @Synchronized
    override fun onContentReplaced(path: Path) {
        pendingEntries.keys.removeIf { it.startsWith(path) }
        if (!path.startsWith(tempDir)) return
        val name = normalizeRelativeName(tempDir, path)
        for ((key, entry) in recorded.metadata.entries) {
            if (entry.specialType != null && (key == name || key.startsWith("$name/"))) {
                recorded.metadata[key] = entry.copy(specialType = null, deviceMajor = 0, deviceMinor = 0)
            }
        }
    }

    override fun onRenamed(source: Path, target: Path) {
        pendingEntries.remove(source.normalize())?.let { pending ->
            pendingEntries[target.normalize()] = pending
        }
        // Carry display metadata over to the new name so a renamed entry keeps showing the
        // archive's recorded owner/group/permissions instead of reverting to blanks.
        val oldName = normalizeRelativeName(tempDir, source)
        val newName = normalizeRelativeName(tempDir, target)
        recorded.rename(oldName, newName)
    }

    /**
     * Fill every still-pending stub before [repack] overwrites the archive they stream from.
     * Any entry that cannot be read aborts the repack (see ARCHITECTURE.md §5.1).
     */
    @Synchronized
    private fun materializeAllForRepack() {
        val byOrdinal = pendingOrdinals(pendingEntries.keys)
        if (byOrdinal.isEmpty()) return
        var current: Path? = null
        val unreached = try {
            requireArchiveAsOpened()
            streamPending(byOrdinal) { path, tar ->
                current = path
                materializeFromCurrentEntry(path, tar)
                current = null
            }
        } catch (e: Exception) {
            throw IOException(repackReadFailure(current, e), e)
        }
        if (unreached.isNotEmpty()) {
            val names = unreached.joinToString(", ") { "'${normalizeRelativeName(tempDir, it)}'" }
            throw IOException("Cannot repack ${archivePath.fileName}: ${unreached.size} entries are no longer in the archive: $names")
        }
    }

    private fun repackReadFailure(entry: Path?, cause: Exception): String {
        val detail = cause.message ?: cause.javaClass.simpleName
        return if (entry == null) {
            "Cannot repack ${archivePath.fileName}: reading it failed: $detail"
        } else {
            "Cannot repack ${archivePath.fileName}: entry '${normalizeRelativeName(tempDir, entry)}' could not be read: $detail"
        }
    }

    override fun repack(from: Path) {
        materializeAllForRepack()
        val outFactory = outputStreamFactory ?: { path -> Files.newOutputStream(path) }
        val linkSets = recorded.hardLinks.linkSets(from)
        repackAtomically(archivePath) { tmpArchive ->
            CompressedStreams.bufferedOutput(outFactory(tmpArchive)).use { raw ->
                TarArchiveOutputStream(raw).use { tar ->
                    tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX)
                    tar.setBigNumberMode(TarArchiveOutputStream.BIGNUMBER_POSIX)
                    forEachArchiveEntry(from) { path, relativeName ->
                        if (Files.isSymbolicLink(path)) {
                            val target = Files.readSymbolicLink(path)
                            val entry = TarArchiveEntry(relativeName, TarArchiveEntry.LF_SYMLINK)
                            entry.linkName = target.toString().replace('\\', '/')
                            entry.setModTime(
                                recorded.times[relativeName] ?: Files.getLastModifiedTime(path, LinkOption.NOFOLLOW_LINKS)
                            )
                            applyRecordedMetadata(entry, relativeName)
                            tar.putArchiveEntry(entry)
                            tar.closeArchiveEntry()
                        } else if (linkSets[relativeName]?.firstName != null) {
                            val entry = TarArchiveEntry(relativeName, TarArchiveEntry.LF_LINK)
                            entry.linkName = linkSets.getValue(relativeName).firstName
                            entry.setModTime(Files.getLastModifiedTime(path))
                            applyRecordedMetadata(entry, relativeName)
                            tar.putArchiveEntry(entry)
                            tar.closeArchiveEntry()
                        } else {
                            linkSets[relativeName]?.firstName = relativeName
                            val attrs = Files.readAttributes(path, BasicFileAttributes::class.java)
                            val special = recorded.metadata[relativeName]
                                ?.takeIf { it.specialType != null && attrs.isRegularFile && attrs.size() == 0L }
                            val entry = if (special?.specialType != null) {
                                TarArchiveEntry(relativeName, special.specialType).also {
                                    it.devMajor = special.deviceMajor
                                    it.devMinor = special.deviceMinor
                                }
                            } else {
                                TarArchiveEntry(path, relativeName)
                            }
                            entry.size = if (attrs.isDirectory) 0 else attrs.size()
                            entry.setModTime(
                                recorded.times[relativeName]?.takeIf { attrs.isDirectory } ?: attrs.lastModifiedTime()
                            )
                            applyRecordedMetadata(entry, relativeName)
                            tar.putArchiveEntry(entry)
                            if (!attrs.isDirectory) {
                                Files.copy(path, tar)
                            }
                            tar.closeArchiveEntry()
                        }
                    }
                    // Re-emit symlink entries that we could not materialize locally. Without this,
                    // editing any file inside a tar on Windows silently strips every symlink.
                    for ((relativeName, linkTarget) in recorded.unresolvedSymlinks) {
                        if (Files.exists(from.resolve(relativeName), LinkOption.NOFOLLOW_LINKS)) continue
                        val entry = TarArchiveEntry(relativeName, TarArchiveEntry.LF_SYMLINK)
                        entry.linkName = linkTarget
                        recorded.times[relativeName]?.let { entry.setModTime(it) }
                        applyRecordedMetadata(entry, relativeName)
                        tar.putArchiveEntry(entry)
                        tar.closeArchiveEntry()
                    }
                }
            }
        }
    }

    private fun applyRecordedMetadata(entry: TarArchiveEntry, relativeName: String) {
        val stored = recorded.metadata[relativeName] ?: return
        entry.mode = stored.mode
        entry.userName = stored.userName
        entry.groupName = stored.groupName
        entry.setUserId(stored.userId)
        entry.setGroupId(stored.groupId)
    }

    override fun recordedTime(path: Path): FileTime? = recorded.times[normalizeRelativeName(tempDir, path)]

    override fun hardLinkSets(): Collection<Set<String>> = recorded.hardLinkSets(tempDir)

    override fun entryMetadata(path: Path): ArchiveEntryMetadata? =
        recorded.metadata[normalizeRelativeName(tempDir, path)]?.let {
            ArchiveEntryMetadata(owner = it.userName, group = it.groupName, permissions = formatPosixMode(it.mode))
        }

    private fun normalizeRelativeName(base: Path, path: Path): String =
        base.relativize(path).toString().replace('\\', '/')

    /** Test-only: records a synthetic unresolved symlink so repack emits it. */
    internal fun markUnresolvedSymlinkForTest(relativeName: String, linkTarget: String) {
        recorded.unresolvedSymlinks[relativeName] = linkTarget
    }
}

private const val SKIP_STEP = 1024L * 1024L
