package io.github.jhspetersson.turtlecommander.vfs

import com.intellij.openapi.diagnostic.thisLogger
import io.github.jhspetersson.turtlecommander.util.formatPosixMode
import org.apache.commons.compress.archivers.cpio.CpioArchiveEntry
import org.apache.commons.compress.archivers.cpio.CpioArchiveInputStream
import org.apache.commons.compress.archivers.cpio.CpioArchiveOutputStream
import org.apache.commons.compress.archivers.cpio.CpioConstants
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime

internal const val CPIO_NAME_ENCODING = "UTF-8"

class CpioFileSystemProvider : VirtualFileSystemProvider {
    companion object {
        val ARCHIVE_EXTENSIONS = setOf("cpio")
    }

    override fun supportsExtension(ext: String): Boolean = ext in ARCHIVE_EXTENSIONS

    override fun create(archivePath: Path): VirtualFileSystem = create(archivePath, null)

    override fun create(archivePath: Path, openProgress: VfsOpenProgress?): VirtualFileSystem =
        CpioVirtualFileSystem(archivePath, openProgress)
}

class CpioVirtualFileSystem(
    override val archivePath: Path,
    openProgress: VfsOpenProgress? = null,
) : AbstractTempDirVirtualFileSystem("turtle-cpio-", openProgress) {

    private data class CpioEntryMetadata(
        val mode: Long,
        val uid: Long,
        val gid: Long,
        val deviceMajor: Long = 0,
        val deviceMinor: Long = 0,
    )

    private val entryMetadata = mutableMapOf<String, CpioEntryMetadata>()
    private val unresolvedSymlinks = linkedMapOf<String, String>()

    override val unresolvedLinks: Map<String, String> get() = unresolvedSymlinks.toMap()
    private val recordedTimes = mutableMapOf<String, FileTime>()
    private val hardLinkGroups = HardLinkGroups()

    init {
        openTempDir()
    }

    override fun extract(into: Path) {
        val progress = takeOpenProgress()
        if (!sniffIsCpio()) throw SilentVfsOpenException()
        entryMetadata.clear()
        unresolvedSymlinks.clear()
        recordedTimes.clear()
        hardLinkGroups.clear()
        val pendingSymlinks = mutableListOf<PendingSymlink>()
        val hardLinks = CpioHardLinks { link, source ->
            hardLinkGroups.record(normalizeRelativeName(into, link), normalizeRelativeName(into, source))
        }
        Files.newInputStream(archivePath).buffered().use { raw ->
            CpioArchiveInputStream(raw, CPIO_NAME_ENCODING).use { cpio ->
                var entry = cpio.nextEntry
                while (entry != null) {
                    if (progress.isCancelled) break
                    val name = entry.name.removePrefix("./").removePrefix("/")
                    progress.onEntry(0, 0, name)
                    if (name.isEmpty() || name == CpioConstants.CPIO_TRAILER) {
                        entry = cpio.nextEntry
                        continue
                    }
                    val entryPath = resolveEntryPath(into, name)
                    if (entryPath == null) {
                        entry = cpio.nextEntry
                        continue
                    }
                    val relativeName = normalizeRelativeName(into, entryPath)
                    entryMetadata[relativeName] = CpioEntryMetadata(
                        entry.mode,
                        entry.getUID(),
                        entry.getGID(),
                        deviceMajor = if (entry.hasSplitDevice()) entry.remoteDeviceMaj else entry.remoteDevice ushr 8,
                        deviceMinor = if (entry.hasSplitDevice()) entry.remoteDeviceMin else entry.remoteDevice and 0xFF,
                    )
                    if (entry.isDirectory || entry.isSymbolicLink) {
                        entry.lastModifiedDate?.time?.takeIf { it > 0 }?.let {
                            recordedTimes[relativeName] = FileTime.fromMillis(it)
                        }
                    }
                    try {
                        when {
                            entry.isDirectory -> Files.createDirectories(entryPath)
                            entry.isSymbolicLink -> {
                                val target = cpio.readBytes().toString(Charsets.UTF_8)
                                pendingSymlinks += PendingSymlink(
                                    entryPath,
                                    target,
                                    entry.lastModifiedDate?.time?.takeIf { it > 0 }?.let { FileTime.fromMillis(it) },
                                )
                            }
                            else -> {
                                Files.createDirectories(entryPath.parent)
                                hardLinks.extractRegularFile(entry, entryPath) { Files.copy(cpio, entryPath) }
                            }
                        }
                        val mtime = entry.lastModifiedDate?.time
                        if (mtime != null && mtime > 0 && Files.exists(entryPath)) {
                            setMtimeNoFollow(entryPath, FileTime.fromMillis(mtime))
                        }
                    } catch (e: Exception) {
                        reportUnextractable(name, e)
                    }
                    entry = cpio.nextEntry
                }
            }
        }
        createConfinedSymlinks(
            into,
            pendingSymlinks,
            onEscaped = {
                thisLogger().warn("Skipping cpio symlink escaping the archive root: ${normalizeRelativeName(into, it.linkPath)} -> ${it.target}")
                unresolvedSymlinks[normalizeRelativeName(into, it.linkPath)] = it.target
            },
            onFailed = { unresolvedSymlinks[normalizeRelativeName(into, it.linkPath)] = it.target },
        )
    }

    @Synchronized
    override fun onContentReplaced(path: Path) {
        if (!path.startsWith(tempDir)) return
        val name = normalizeRelativeName(tempDir, path)
        for ((key, recorded) in entryMetadata.entries) {
            if (recorded.mode.isSpecial() && (key == name || key.startsWith("$name/"))) {
                val regular = (recorded.mode and TYPE_MASK.inv()) or CpioConstants.C_ISREG.toLong()
                entryMetadata[key] = recorded.copy(mode = regular, deviceMajor = 0, deviceMinor = 0)
            }
        }
    }

    override fun onRenamed(source: Path, target: Path) {
        val oldName = normalizeRelativeName(tempDir, source)
        val newName = normalizeRelativeName(tempDir, target)
        entryMetadata.renameEntryKeys(oldName, newName)
        recordedTimes.renameEntryKeys(oldName, newName)
        hardLinkGroups.rename(oldName, newName)
        unresolvedSymlinks.renameEntryKeys(oldName, newName)
    }

    override fun repack(from: Path) {
        val linkSets = hardLinkGroups.linkSets(from)
        var lastInode = 0L
        repackAtomically(archivePath) { target ->
            Files.newOutputStream(target).buffered().use { raw ->
                CpioArchiveOutputStream(raw, CPIO_NAME_ENCODING).use { cpio ->
                    forEachArchiveEntry(from) { path, relativeName ->
                        val metadata = entryMetadata[relativeName]
                        if (Files.isSymbolicLink(path)) {
                            val linkTarget = Files.readSymbolicLink(path).toString().replace('\\', '/')
                            val time = recordedTimes[relativeName]
                                ?: Files.getLastModifiedTime(path, LinkOption.NOFOLLOW_LINKS)
                            writeSymlinkEntry(cpio, relativeName, linkTarget, time, ++lastInode)
                        } else {
                            val attrs = Files.readAttributes(path, BasicFileAttributes::class.java)
                            val entry = CpioArchiveEntry(relativeName)
                            val linkSet = linkSets[relativeName]
                            if (linkSet == null) {
                                entry.inode = ++lastInode
                            } else {
                                if (linkSet.inode == 0L) linkSet.inode = ++lastInode
                                linkSet.written++
                                entry.inode = linkSet.inode
                                entry.numberOfLinks = linkSet.size.toLong()
                            }
                            val carriesData = !attrs.isDirectory && (linkSet == null || linkSet.written == linkSet.size)
                            if (attrs.isDirectory) {
                                entry.size = 0
                                entry.mode = metadata?.mode?.takeIf { it.isType(CpioConstants.C_ISDIR) }
                                    ?: DEFAULT_DIR_MODE
                            } else {
                                entry.size = if (carriesData) attrs.size() else 0
                                val special = metadata?.takeIf { attrs.size() == 0L && it.mode.isSpecial() }
                                if (special != null) {
                                    entry.remoteDeviceMaj = special.deviceMajor
                                    entry.remoteDeviceMin = special.deviceMinor
                                }
                                entry.mode = special?.mode
                                    ?: metadata?.mode?.takeIf { it.isType(CpioConstants.C_ISREG) }
                                    ?: DEFAULT_FILE_MODE
                            }
                            entry.setUID(metadata?.uid ?: 0)
                            entry.setGID(metadata?.gid ?: 0)
                            val time = recordedTimes[relativeName]?.takeIf { attrs.isDirectory }
                                ?: attrs.lastModifiedTime()
                            entry.time = time.toMillis() / 1000
                            cpio.putArchiveEntry(entry)
                            if (carriesData) {
                                Files.copy(path, cpio)
                            }
                            cpio.closeArchiveEntry()
                        }
                    }
                    for ((relativeName, linkTarget) in unresolvedSymlinks) {
                        if (Files.exists(from.resolve(relativeName), LinkOption.NOFOLLOW_LINKS)) continue
                        writeSymlinkEntry(cpio, relativeName, linkTarget, recordedTimes[relativeName], ++lastInode)
                    }
                }
            }
        }
    }

    private fun writeSymlinkEntry(
        cpio: CpioArchiveOutputStream,
        relativeName: String,
        linkTarget: String,
        time: FileTime?,
        inode: Long,
    ) {
        val body = linkTarget.toByteArray(Charsets.UTF_8)
        val entry = CpioArchiveEntry(relativeName)
        entry.mode = entryMetadata[relativeName]?.mode?.takeIf { it.isType(CpioConstants.C_ISLNK) }
            ?: DEFAULT_SYMLINK_MODE
        entry.size = body.size.toLong()
        entry.setUID(entryMetadata[relativeName]?.uid ?: 0)
        entry.setGID(entryMetadata[relativeName]?.gid ?: 0)
        time?.let { entry.time = it.toMillis() / 1000 }
        entry.inode = inode
        cpio.putArchiveEntry(entry)
        cpio.write(body)
        cpio.closeArchiveEntry()
    }

    override fun recordedTime(path: Path): FileTime? = recordedTimes[normalizeRelativeName(tempDir, path)]

    override fun hardLinkSets(): Collection<Set<String>> =
        hardLinkGroups.linkSets(tempDir).entries.groupBy({ it.value }, { it.key }).values.map { it.toSet() }

    override fun entryMetadata(path: Path): ArchiveEntryMetadata? {
        val metadata = entryMetadata[normalizeRelativeName(tempDir, path)] ?: return null
        return ArchiveEntryMetadata(
            owner = metadata.uid.toString(),
            group = metadata.gid.toString(),
            permissions = formatPosixMode(metadata.mode.toInt()),
        )
    }

    private fun CpioArchiveEntry.hasSplitDevice(): Boolean =
        format == CpioConstants.FORMAT_NEW || format == CpioConstants.FORMAT_NEW_CRC

    private fun Long.isType(type: Int): Boolean = (this and TYPE_MASK) == type.toLong()

    private fun Long.isSpecial(): Boolean =
        isType(CpioConstants.C_ISCHR) || isType(CpioConstants.C_ISBLK) || isType(CpioConstants.C_ISFIFO) || isType(CpioConstants.C_ISSOCK)

    private fun normalizeRelativeName(base: Path, path: Path): String =
        base.relativize(path).toString().replace('\\', '/')

    private fun sniffIsCpio(): Boolean {
        val header = ByteArray(6)
        val read = try {
            Files.newInputStream(archivePath).use { it.readNBytes(header, 0, header.size) }
        } catch (_: Exception) {
            return false
        }
        if (read >= 2) {
            val leMagic = (header[0].toInt() and 0xFF) or ((header[1].toInt() and 0xFF) shl 8)
            val beMagic = ((header[0].toInt() and 0xFF) shl 8) or (header[1].toInt() and 0xFF)
            if (leMagic == CpioConstants.MAGIC_OLD_BINARY || beMagic == CpioConstants.MAGIC_OLD_BINARY) {
                return true
            }
        }
        if (read < header.size) return false
        return when (String(header, Charsets.US_ASCII)) {
            CpioConstants.MAGIC_NEW, CpioConstants.MAGIC_NEW_CRC, CpioConstants.MAGIC_OLD_ASCII -> true
            else -> false
        }
    }

    companion object {
        private const val TYPE_MASK = 0xF000L
        private val DEFAULT_FILE_MODE = (CpioConstants.C_ISREG or 0x1A4).toLong()
        private val DEFAULT_DIR_MODE = (CpioConstants.C_ISDIR or 0x1ED).toLong()
        private val DEFAULT_SYMLINK_MODE = (CpioConstants.C_ISLNK or 0x1FF).toLong()
    }
}
