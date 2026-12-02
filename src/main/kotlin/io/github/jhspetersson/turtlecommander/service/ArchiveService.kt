package io.github.jhspetersson.turtlecommander.service

import com.intellij.openapi.components.Service
import com.intellij.openapi.diagnostic.thisLogger
import io.github.jhspetersson.turtlecommander.operation.TarOutputStream
import io.github.jhspetersson.turtlecommander.util.deleteIfExistsClearingReadOnly
import io.github.jhspetersson.turtlecommander.util.descendUnlessCycle
import io.github.jhspetersson.turtlecommander.util.refusePipeOrDevice
import io.github.jhspetersson.turtlecommander.vfs.CompressedStreams
import io.github.jhspetersson.turtlecommander.vfs.OpenVfsRegistry
import io.github.jhspetersson.turtlecommander.vfs.VfsOpenCancelledException
import io.github.jhspetersson.turtlecommander.vfs.VfsOpenProgress
import io.github.jhspetersson.turtlecommander.vfs.VirtualFileSystemRegistry
import io.github.jhspetersson.turtlecommander.vfs.replaceAtomically
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.apache.commons.compress.archivers.ar.ArArchiveInputStream
import org.apache.commons.compress.archivers.sevenz.SevenZFile
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.archivers.zip.ZipFile
import org.apache.commons.compress.compressors.zstandard.ZstdCompressorInputStream
import java.io.BufferedOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.*
import java.nio.file.attribute.BasicFileAttributes
import java.util.zip.GZIPOutputStream

/**
 * One-shot decision returned by the per-file overwrite prompt. The seven values cover
 * the practical Total-Commander-style button set: act on this one, act on all, the
 * mtime-aware "if older" variants, and a global cancel.
 */
enum class OverwriteResponse {
    OVERWRITE,
    SKIP,
    OVERWRITE_ALL,
    SKIP_ALL,
    /** Overwrite this single file iff source mtime is strictly newer than target. */
    OVERWRITE_IF_OLDER,
    /** Apply the if-older rule to the current file and every remaining file in the run. */
    OVERWRITE_ALL_IF_OLDER,
    /** Abort the whole copy/move/extract operation immediately. */
    CANCEL,
}

/**
 * Long-lived policy carried across the whole copy/move/extract loop. The per-file dialog
 * may upgrade [ASK] to one of the other values; once set, the loop stops asking.
 */
enum class OverwritePolicy { ASK, OVERWRITE_ALL, SKIP_ALL, IF_OLDER }

@Service(Service.Level.PROJECT)
class ArchiveService {

    suspend fun packZip(
        archivePath: Path,
        sourcePaths: List<Path>,
        appendToExisting: Boolean,
        onProgress: (packedCount: Int, fileName: String) -> Unit,
        onError: (path: Path, error: Exception) -> Unit,
        isCancelled: () -> Boolean,
    ): Int = withContext(Dispatchers.IO) {
        OpenVfsRegistry.materializeTreesIfNeeded(sourcePaths)
        packStaged(archivePath, isCancelled) { staged ->
            if (appendToExisting && Files.exists(archivePath)) {
                Files.copy(archivePath, staged)
            }
            // Single counter: the progress UI and the method's return value must agree on what
            // "packed" means. We count files only — directory entries are created implicitly by
            // walkFileTree and are not interesting to the user as progress ticks.
            var successCount = 0
            var directoryCount = 0
            var failureCount = 0
            val reportError = { path: Path, error: Exception ->
                failureCount++
                onError(path, error)
            }
            val entryNames = PackEntryNames(sourcePaths)
            FileSystems.newFileSystem(staged, mapOf("create" to "true", "useTempFile" to "true")).use { zipFs ->
                fun packDirectory(directory: Path, entryName: String, inside: List<Path>) {
                    var within = inside
                    var top = directory
                    if (Files.isSymbolicLink(directory)) {
                        val real = directory.toRealPath()
                        within = inside + listOfNotNull(directory.toAbsolutePath().parent?.toRealPath())
                        if (within.any { it.startsWith(real) }) {
                            reportError(directory, IOException("\"${directory.fileName}\" links back into a folder being packed"))
                            return
                        }
                        top = real
                    }
                    Files.walkFileTree(top, object : SimpleFileVisitor<Path>() {
                        fun nameOf(path: Path): String {
                            val relative = top.relativize(path).toString().replace("\\", "/")
                            return if (relative.isEmpty()) entryName else "$entryName/$relative"
                        }

                        override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                            if (isCancelled()) return FileVisitResult.TERMINATE
                            val zipDir = zipFs.getPath(nameOf(dir))
                            try { Files.createDirectories(zipDir) } catch (_: FileAlreadyExistsException) {}
                            Files.setLastModifiedTime(zipDir, attrs.lastModifiedTime())
                            directoryCount++
                            onProgress(successCount, dir.fileName.toString())
                            return if (dir == top) FileVisitResult.CONTINUE else descendUnlessCycle(dir, attrs)
                        }

                        override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                            if (isCancelled()) return FileVisitResult.TERMINATE
                            try {
                                if (attrs.isSymbolicLink && Files.isDirectory(file)) {
                                    packDirectory(file, nameOf(file), within)
                                    return FileVisitResult.CONTINUE
                                }
                                OpenVfsRegistry.materializeIfNeeded(file)
                                copyPreservingAttributes(file, zipFs.getPath(nameOf(file)), replaceExisting = true)
                                successCount++
                                onProgress(successCount, file.fileName.toString())
                            } catch (e: Exception) {
                                reportError(file, e)
                            }
                            return FileVisitResult.CONTINUE
                        }

                        override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult {
                            if (isCancelled()) return FileVisitResult.TERMINATE
                            reportError(file, exc)
                            return FileVisitResult.CONTINUE
                        }
                    })
                }

                for (source in sourcePaths) {
                    if (isCancelled()) break
                    val base = entryNames.baseOf(source)
                    if (!entryNames.claim(source)) {
                        reportError(source, entryNames.clash(source))
                        continue
                    }
                    if (Files.isDirectory(source)) {
                        packDirectory(source, base.relativize(source).toString().replace("\\", "/"), emptyList())
                    } else {
                        try {
                            OpenVfsRegistry.materializeIfNeeded(source)
                            val zipEntry = zipFs.getPath(entryNames.nameOf(source))
                            zipEntry.parent?.let { Files.createDirectories(it) }
                            copyPreservingAttributes(source, zipEntry, replaceExisting = true)
                            successCount++
                            onProgress(successCount, source.fileName.toString())
                        } catch (e: Exception) {
                            reportError(source, e)
                        }
                    }
                }
            }
            PackTally(successCount, directoryCount, failureCount)
        }
    }

    suspend fun packTarGz(
        archivePath: Path,
        sourcePaths: List<Path>,
        onProgress: (packedCount: Int, fileName: String) -> Unit,
        onError: (path: Path, error: Exception) -> Unit,
        isCancelled: () -> Boolean,
    ): Int = withContext(Dispatchers.IO) {
        OpenVfsRegistry.materializeTreesIfNeeded(sourcePaths)
        packStaged(archivePath, isCancelled) { staged ->
            var successCount = 0
            var directoryCount = 0
            var failureCount = 0
            val reportError = { path: Path, error: Exception ->
                failureCount++
                onError(path, error)
            }
            val entryNames = PackEntryNames(sourcePaths)
            BufferedOutputStream(Files.newOutputStream(staged)).use { fos ->
                GZIPOutputStream(fos).use { gzos ->
                    TarOutputStream(gzos).use { tarOs ->
                        for (source in sourcePaths) {
                            if (isCancelled()) break
                            val base = entryNames.baseOf(source)
                            if (!entryNames.claim(source)) {
                                reportError(source, entryNames.clash(source))
                                continue
                            }
                            if (Files.isDirectory(source)) {
                                Files.walkFileTree(source, object : SimpleFileVisitor<Path>() {
                                    override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                                        if (isCancelled()) return FileVisitResult.TERMINATE
                                        val relativePath = base.relativize(dir).toString().replace("\\", "/")
                                        if (relativePath.isNotEmpty()) {
                                            tarOs.putDirectoryEntry("$relativePath/", attrs.lastModifiedTime().toMillis(), TarOutputStream.modeOf(dir, attrs))
                                            directoryCount++
                                        }
                                        onProgress(successCount, dir.fileName.toString())
                                        return if (dir == source) FileVisitResult.CONTINUE else descendUnlessCycle(dir, attrs)
                                    }

                                    override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                                        if (isCancelled()) return FileVisitResult.TERMINATE
                                        try {
                                            val relativePath = base.relativize(file).toString().replace("\\", "/")
                                            putTarEntry(tarOs, relativePath, file, attrs)
                                            successCount++
                                            onProgress(successCount, file.fileName.toString())
                                        } catch (e: Exception) {
                                            reportError(file, e)
                                        }
                                        return FileVisitResult.CONTINUE
                                    }

                                    override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult {
                                        if (isCancelled()) return FileVisitResult.TERMINATE
                                        reportError(file, exc)
                                        return FileVisitResult.CONTINUE
                                    }
                                })
                            } else {
                                try {
                                    val attrs = Files.readAttributes(source, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
                                    putTarEntry(tarOs, entryNames.nameOf(source), source, attrs)
                                    successCount++
                                    onProgress(successCount, source.fileName.toString())
                                } catch (e: Exception) {
                                    reportError(source, e)
                                }
                            }
                        }
                        tarOs.finish()
                    }
                }
            }
            PackTally(successCount, directoryCount, failureCount)
        }
    }

    private fun putTarEntry(tarOs: TarOutputStream, name: String, file: Path, attrs: BasicFileAttributes) {
        val modTime = attrs.lastModifiedTime().toMillis()
        if (attrs.isSymbolicLink) {
            tarOs.putSymlinkEntry(name, Files.readSymbolicLink(file).toString().replace('\\', '/'), modTime)
        } else {
            refusePipeOrDevice(file)
            tarOs.putFileEntry(name, file, modTime, TarOutputStream.modeOf(file, attrs))
        }
    }

    private class PackEntryNames(sources: List<Path>) {
        private val sharedBase: Path? = sharedBaseOf(sources)
        private val claimed = HashMap<String, Path>()

        fun baseOf(source: Path): Path = sharedBase ?: source.parent ?: source

        fun nameOf(source: Path): String {
            val relative = baseOf(source).relativize(source).toString().replace("\\", "/")
            return relative.ifEmpty { source.fileName?.toString().orEmpty() }
        }

        fun claim(source: Path): Boolean {
            val owner = claimed.getOrPut(nameOf(source)) { source }
            return owner == source
        }

        fun clash(source: Path): IOException =
            IOException("\"${nameOf(source)}\" is already in the archive from ${claimed[nameOf(source)]}")

        private fun sharedBaseOf(sources: List<Path>): Path? {
            val names = sources.map { it.fileName?.toString() }
            if (names.toSet().size == names.size) return null
            if (sources.any { !it.isAbsolute }) return null
            var base = sources.first().parent ?: return null
            while (sources.any { it.fileSystem != base.fileSystem || !it.startsWith(base) || it == base }) {
                base = base.parent ?: return null
            }
            return base
        }
    }

    private class PackTally(val files: Int, val directories: Int, val failures: Int) {
        val worthKeeping: Boolean get() = files > 0 || (directories > 0 && failures == 0)
    }

    private fun packStaged(archivePath: Path, isCancelled: () -> Boolean, write: (Path) -> PackTally): Int {
        val dir = archivePath.toAbsolutePath().normalize().parent
            ?: throw IOException("Cannot pack into an archive with no parent directory: $archivePath")
        val staged = Files.createTempFile(dir, "tc-pack-", ".tmp")
        try {
            Files.delete(staged)
            val tally = write(staged)
            if (tally.worthKeeping && !isCancelled()) {
                replaceAtomically(staged, archivePath)
            }
            return tally.files
        } finally {
            runCatching { Files.deleteIfExists(staged) }
        }
    }

    suspend fun countArchiveEntries(archivePath: Path, openProgress: VfsOpenProgress? = null): Int = withContext(Dispatchers.IO) {
        // Prefer a header-only scan: the previous VFS-based count extracted the archive
        // to a temp directory, which doubled the work of a subsequent
        // extractArchiveWithProgress call. For known formats we can enumerate entries
        // without decompressing file bodies.
        try {
            val fast = countArchiveEntriesFast(archivePath)
            if (fast >= 0) return@withContext fast
        } catch (e: Exception) {
            thisLogger().debug("Header-only count failed for $archivePath, falling back to VFS walk", e)
        }
        countArchiveEntriesViaVfs(archivePath, openProgress)
    }

    /** Returns entry count via header-only scan, or -1 if the format isn't recognized. */
    internal fun countArchiveEntriesFast(archivePath: Path): Int {
        // A `.tar`/`.ar`/`.zip` etc. that lives as a stub inside a lazy parent VFS (.iso)
        // must be streamed to disk before the header-only readers can inspect it.
        OpenVfsRegistry.materializeIfNeeded(archivePath)
        val name = archivePath.fileName?.toString()?.lowercase() ?: return -1
        return when {
            name.endsWith(".zip") || name.endsWith(".jar") || name.endsWith(".war") ||
                name.endsWith(".ear") || name.endsWith(".apk") ||
                name.endsWith(".aar") || name.endsWith(".aab") || name.endsWith(".apkg") ||
                name.endsWith(".xapk") || name.endsWith(".apks") || name.endsWith(".apkm") ||
                name.endsWith(".vsix") || name.endsWith(".ipa") ||
                name.endsWith(".appx") || name.endsWith(".appxbundle") ||
                name.endsWith(".msix") || name.endsWith(".msixbundle") ||
                name.endsWith(".xps") || name.endsWith(".oxps") ||
                name.endsWith(".kmz") || name.endsWith(".usdz") ||
                name.endsWith(".oxt") ||
                name.endsWith(".pk3") || name.endsWith(".pk4") ||
                name.endsWith(".jmod") -> countZipEntries(archivePath)
            name.endsWith(".7z") || name.endsWith(".cb7") -> countSevenZEntries(archivePath)
            name.endsWith(".tar.gz") || name.endsWith(".tgz") ->
                countTarCompressed(archivePath) { CompressedStreams.gzipInput(it) }
            name.endsWith(".tar.bz2") || name.endsWith(".tbz2") || name.endsWith(".tbz") ->
                countTarCompressed(archivePath) { CompressedStreams.bzip2Input(it) }
            name.endsWith(".tar.xz") || name.endsWith(".txz") ->
                countTarCompressed(archivePath) { CompressedStreams.xzInput(it) }
            name.endsWith(".tar.zst") || name.endsWith(".tzst") ->
                countTarCompressed(archivePath) { ZstdCompressorInputStream(it) }
            name.endsWith(".tar") || name.endsWith(".cbt") ->
                countTarEntries(Files.newInputStream(archivePath))
            name.endsWith(".ar") || name.endsWith(".deb") || name.endsWith(".a") ->
                countArEntries(archivePath)
            // Standalone single-file compressors wrap exactly one inner file.
            name.endsWith(".gz") || name.endsWith(".bz2") || name.endsWith(".xz") ||
                name.endsWith(".zst") -> 1
            else -> -1
        }
    }

    private fun countZipEntries(archivePath: Path): Int =
        ZipFile.builder().setPath(archivePath).get().use { zf ->
            var c = 0
            val it = zf.entries
            while (it.hasMoreElements()) { it.nextElement(); c++ }
            c
        }

    private fun countSevenZEntries(archivePath: Path): Int =
        SevenZFile.builder().setPath(archivePath).get().use { szf ->
            var c = 0
            while (szf.nextEntry != null) c++
            c
        }

    /**
     * Opens [archivePath], wraps the stream with [wrap] (the compressor constructor),
     * and counts tar entries. Closes the raw file stream if the compressor constructor
     * throws — otherwise the stream would leak on corrupt archives.
     */
    internal fun countTarCompressed(archivePath: Path, wrap: (InputStream) -> InputStream): Int =
        countTarCompressed(Files.newInputStream(archivePath), wrap)

    internal fun countTarCompressed(raw: InputStream, wrap: (InputStream) -> InputStream): Int =
        countTarEntries(CompressedStreams.wrapInput(raw, wrap))

    private fun countTarEntries(raw: InputStream): Int =
        raw.use { input ->
            TarArchiveInputStream(input).use { tar ->
                var c = 0
                while (tar.nextEntry != null) c++
                c
            }
        }

    private fun countArEntries(archivePath: Path): Int =
        Files.newInputStream(archivePath).use { input ->
            ArArchiveInputStream(input).use { ar ->
                var c = 0
                while (ar.nextEntry != null) c++
                c
            }
        }

    private fun countArchiveEntriesViaVfs(archivePath: Path, openProgress: VfsOpenProgress? = null): Int {
        var count = 0
        try {
            VirtualFileSystemRegistry.create(archivePath, openProgress).use { vfs ->
                val root = vfs.root
                Files.walkFileTree(root, object : SimpleFileVisitor<Path>() {
                    override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                        count++
                        return FileVisitResult.CONTINUE
                    }

                    override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                        if (dir != root) count++
                        return FileVisitResult.CONTINUE
                    }
                })
            }
        } catch (_: Exception) {
        }
        return count
    }

    suspend fun extractArchiveWithProgress(
        archivePath: Path,
        destination: Path,
        initialPolicy: OverwritePolicy,
        onProgress: suspend (extractedCount: Int, currentFile: String) -> Unit,
        onOverwriteConfirm: suspend (path: Path) -> OverwriteResponse,
        onError: suspend (path: Path, error: Exception) -> Unit,
        isCancelled: () -> Boolean,
        openProgress: VfsOpenProgress? = null,
    ): Unit = withContext(Dispatchers.IO) {
        var extractedCount = 0
        var policy = initialPolicy

        try {
            VirtualFileSystemRegistry.create(archivePath, openProgress).use { vfs ->
                val root = vfs.root
                data class VfsEntry(val sourcePath: Path, val relativePath: String, val isDirectory: Boolean)
                val entries = mutableListOf<VfsEntry>()
                Files.walkFileTree(root, object : SimpleFileVisitor<Path>() {
                    override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                        if (dir != root) {
                            entries.add(VfsEntry(dir, root.relativize(dir).toString(), true))
                        }
                        return FileVisitResult.CONTINUE
                    }
                    override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                        entries.add(VfsEntry(file, root.relativize(file).toString(), false))
                        return FileVisitResult.CONTINUE
                    }
                })
                vfs.materializeAll(entries.filter { !it.isDirectory }.map { it.sourcePath })
                val linksLast = entries.sortedBy { Files.isSymbolicLink(it.sourcePath) }
                loop@ for ((sourcePath, relativePath, isDirectory) in linksLast) {
                    if (isCancelled()) break
                    if (isDirectory) {
                        val targetDir = destination.resolve(relativePath)
                        try {
                            Files.createDirectories(targetDir)
                        } catch (e: Exception) {
                            onError(targetDir, e)
                        }
                    } else {
                        val targetFile = destination.resolve(relativePath)
                        try {
                            // Lazy VFSs (currently .iso) populate the temp dir with sparse
                            // stubs; without this the copies below would write zero-filled
                            // files of the right size.
                            OpenVfsRegistry.materializeIfNeeded(sourcePath)
                            Files.createDirectories(targetFile.parent)
                            if (Files.exists(targetFile) || Files.isSymbolicLink(targetFile)) {
                                val action = resolveExtractAction(
                                    sourcePath, targetFile, policy, onOverwriteConfirm,
                                ) { policy = it }
                                when (action) {
                                    ExtractAction.OVERWRITE ->
                                        copyExtracted(sourcePath, targetFile, replaceExisting = true)
                                    ExtractAction.SKIP -> { /* nothing */ }
                                    ExtractAction.CANCEL -> break@loop
                                }
                            } else {
                                copyExtracted(sourcePath, targetFile, replaceExisting = false)
                            }
                        } catch (e: Exception) {
                            onError(targetFile, e)
                        }
                    }
                    extractedCount++
                    onProgress(extractedCount, relativePath)
                }
            }
        } catch (_: VfsOpenCancelledException) {
        } catch (e: Exception) {
            thisLogger().warn("Failed to extract archive $archivePath: ${e.message}")
            onError(archivePath, e)
        }
    }

    private fun copyExtracted(source: Path, target: Path, replaceExisting: Boolean) {
        if (!Files.isSymbolicLink(source) || source.fileSystem.provider() != target.fileSystem.provider()) {
            copyPreservingAttributes(source, target, replaceExisting)
            return
        }
        val linkTarget = Files.readSymbolicLink(source)
        if (replaceExisting) deleteIfExistsClearingReadOnly(target)
        Files.createSymbolicLink(target, linkTarget)
    }

    private enum class ExtractAction { OVERWRITE, SKIP, CANCEL }

    /**
     * Mirror of FileOperationService.resolveOverwriteAction for the extract path. The
     * service is in the same module but extract is the only consumer that can't sit
     * on the FileOperationService instance directly (it works through a VFS), so the
     * decision logic is duplicated rather than dragged through another dependency.
     */
    private suspend fun resolveExtractAction(
        source: Path,
        target: Path,
        policy: OverwritePolicy,
        onOverwriteConfirm: suspend (Path) -> OverwriteResponse,
        setPolicy: (OverwritePolicy) -> Unit,
    ): ExtractAction = when (policy) {
        OverwritePolicy.OVERWRITE_ALL -> ExtractAction.OVERWRITE
        OverwritePolicy.SKIP_ALL -> ExtractAction.SKIP
        OverwritePolicy.IF_OLDER -> ifOlder(source, target)
        OverwritePolicy.ASK -> when (onOverwriteConfirm(target)) {
            OverwriteResponse.OVERWRITE -> ExtractAction.OVERWRITE
            OverwriteResponse.SKIP -> ExtractAction.SKIP
            OverwriteResponse.OVERWRITE_ALL -> {
                setPolicy(OverwritePolicy.OVERWRITE_ALL); ExtractAction.OVERWRITE
            }
            OverwriteResponse.SKIP_ALL -> {
                setPolicy(OverwritePolicy.SKIP_ALL); ExtractAction.SKIP
            }
            OverwriteResponse.OVERWRITE_IF_OLDER -> ifOlder(source, target)
            OverwriteResponse.OVERWRITE_ALL_IF_OLDER -> {
                setPolicy(OverwritePolicy.IF_OLDER); ifOlder(source, target)
            }
            OverwriteResponse.CANCEL -> ExtractAction.CANCEL
        }
    }

    private fun ifOlder(source: Path, target: Path): ExtractAction {
        val sourceNewer = try {
            Files.getLastModifiedTime(source) > Files.getLastModifiedTime(target)
        } catch (_: Exception) {
            true
        }
        return if (sourceNewer) ExtractAction.OVERWRITE else ExtractAction.SKIP
    }
}
