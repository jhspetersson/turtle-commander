package io.github.jhspetersson.turtlecommander.service
import java.security.MessageDigest

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.util.ui.ImageUtil
import io.github.jhspetersson.turtlecommander.settings.ThumbnailSize
import io.github.jhspetersson.turtlecommander.settings.TurtleCommanderSettings
import io.github.jhspetersson.turtlecommander.util.isPipeOrDevice
import io.github.jhspetersson.turtlecommander.vfs.OpenVfsRegistry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.Component
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.util.concurrent.ConcurrentHashMap
import javax.imageio.ImageIO
import javax.imageio.ImageReadParam
import javax.imageio.stream.ImageInputStream
import javax.swing.Icon

@Service(Service.Level.APP)
class ThumbnailCache(private val scope: CoroutineScope) {

    /**
     * Bounded-parallelism IO dispatcher. Replaces the explicit Semaphore(4) the previous
     * virtual-thread implementation used: limitedParallelism gives the same "at most N
     * concurrent loads" guarantee while reading more naturally than acquire/release pairs.
     */
    @Suppress("OPT_IN_USAGE")
    private val thumbnailDispatcher = Dispatchers.IO.limitedParallelism(MAX_CONCURRENT_LOADS)

    private val cacheDir: Path by lazy {
        val dir = Path.of(PathManager.getSystemPath(), CACHE_DIR_NAME)
        Files.createDirectories(dir)
        dir
    }

    /** In-memory cache: absolute file path -> loaded thumbnail icon, LRU-bounded by retained bitmap bytes */
    private val memoryCache = BoundedIconCache { memoryBudgetBytes }

    /** Files whose last decode attempt failed, keyed by path with the mtime that was tried */
    private val undecodable = object : LinkedHashMap<Path, Long>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Path, Long>?): Boolean =
            size > MAX_UNDECODABLE_ENTRIES
    }

    /** Tracks which files are currently being loaded to avoid duplicate work */
    private val loading = ConcurrentHashMap.newKeySet<Path>()

    private val bulkPrefetches = ConcurrentHashMap<Path, Job>()

    internal var memoryBudgetBytes: Long = DEFAULT_MEMORY_BUDGET_BYTES

    internal var diskBudgetBytes: Long = DEFAULT_DISK_BUDGET_BYTES

    private val diskLock = Any()
    private var diskBytes = -1L

    internal fun isLoading(path: Path): Boolean = path in loading

    internal fun isKnownUndecodable(path: Path): Boolean =
        synchronized(undecodable) { undecodable.containsKey(path) }

    private fun isKnownUndecodable(path: Path, stamp: Long): Boolean =
        synchronized(undecodable) { undecodable[path] == stamp }

    private fun rememberUndecodable(path: Path, stamp: Long) {
        synchronized(undecodable) { undecodable[path] = stamp }
    }

    private fun forgetUndecodable(predicate: (Path) -> Boolean) {
        synchronized(undecodable) { undecodable.keys.removeAll(predicate) }
    }

    fun getCachedThumbnail(path: Path): Icon? {
        return memoryCache.get(path)
    }

    fun isCurrent(path: Path, lastModified: FileTime?): Boolean =
        memoryCache.isCurrent(path, lastModified?.toMillis() ?: 0L)

    /**
     * Drop the in-memory icon cache without touching the on-disk cache. Called
     * when the user changes the thumbnail size preset so visible cells re-render
     * at the new logical size on the next paint.
     */
    fun clearMemoryCache() {
        memoryCache.clear()
    }

    private fun currentSize(): ThumbnailSize {
        return ThumbnailSize.fromName(TurtleCommanderSettings.getInstance().state.thumbnailSize)
    }

    /**
     * Fire-and-forget thumbnail load. [onReady] runs on the EDT once the icon lands in
     * [memoryCache] — callers no longer need their own SwingUtilities.invokeLater wrapper.
     * Cancellation is cooperative: the [isStillVisible] gate is re-checked before each
     * expensive step, and the whole job participates in the application-scoped CoroutineScope
     * so it cancels cleanly on shutdown.
     */
    fun requestThumbnail(path: Path, lastModified: FileTime?, isStillVisible: () -> Boolean, onReady: () -> Unit): Boolean {
        val stamp = lastModified?.toMillis() ?: 0L
        if (memoryCache.isCurrent(path, stamp)) return false
        if (isKnownUndecodable(path, stamp)) return false
        if (!loading.add(path)) return false

        scope.launch(thumbnailDispatcher) {
            try {
                if (memoryCache.isCurrent(path, stamp)) return@launch
                if (!isStillVisible()) return@launch
                ensureActive()
                val generation = memoryCache.generation()
                val icon = loadOrCreateThumbnail(path, lastModified, currentSize())
                if (icon == null) {
                    rememberUndecodable(path, stamp)
                    memoryCache.removeIf { it == path }
                    return@launch
                }
                ensureActive()
                val bytes = (icon as? HighQualityImageIcon)?.retainedBytes ?: 0L
                if (!memoryCache.putIfCurrent(path, icon, bytes, stamp, generation)) loading.remove(path)
                withContext(Dispatchers.EDT) { onReady() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                rememberUndecodable(path, stamp)
                memoryCache.removeIf { it == path }
                thisLogger().debug("Failed to create thumbnail for $path: ${e.message}")
            } finally {
                loading.remove(path)
            }
        }
        return true
    }

    fun directoryRefreshed(directory: Path) {
        forgetUndecodable { it.parent == directory }
    }

    fun evictDirectory(directory: Path) {
        val evicted = memoryCache.removeIf { it.startsWith(directory) }
        forgetUndecodable { it.startsWith(directory) }
        if (evicted.isNotEmpty()) {
            scope.launch(Dispatchers.IO) {
                for (sourcePath in evicted) {
                    try {
                        val cachePath = getCachePath(sourcePath) ?: continue
                        Files.deleteIfExists(cachePath)
                    } catch (_: Exception) {}
                }
            }
        }
    }

    fun getCacheSize(): Long {
        return try {
            if (!Files.isDirectory(cacheDir)) return 0L
            Files.list(cacheDir).use { stream ->
                stream.mapToLong { path ->
                    try { Files.size(path) } catch (_: Exception) { 0L }
                }.sum()
            }
        } catch (_: Exception) {
            0L
        }
    }

    fun clearCache() {
        memoryCache.clear()
        forgetUndecodable { true }
        synchronized(diskLock) {
            diskBytes = -1L
            try {
                if (!Files.isDirectory(cacheDir)) return
                Files.list(cacheDir).use { stream ->
                    stream.forEach { path ->
                        try { Files.deleteIfExists(path) } catch (_: Exception) {}
                    }
                }
            } catch (_: Exception) {}
        }
    }

    private suspend fun loadOrCreateThumbnail(path: Path, lastModified: FileTime?, size: ThumbnailSize): Icon? {
        val cachePath = getCachePath(path, size.cacheSize)
        val modMillis = lastModified?.toMillis() ?: 0L

        if (cachePath != null && Files.exists(cachePath)) {
            val cached = readDiskCache(cachePath, modMillis)
            if (cached != null) return HighQualityImageIcon(cached, size.displaySize)
        }

        // Generate thumbnail from source using subsampled reading
        val thumb = readSubsampledThumbnail(path, size.cacheSize) ?: return null

        // Write to disk cache
        if (cachePath != null) {
            try {
                Files.createDirectories(cachePath.parent)
                ImageIO.write(thumb, "png", cachePath.toFile())
                if (modMillis > 0) {
                    Files.setLastModifiedTime(cachePath, FileTime.fromMillis(modMillis))
                }
                recordDiskWrite(cachePath)
            } catch (e: Exception) {
                thisLogger().debug("Failed to write thumbnail cache for $path: ${e.message}")
            }
        }

        return HighQualityImageIcon(thumb, size.displaySize)
    }

    private fun readDiskCache(cachePath: Path, modMillis: Long): BufferedImage? {
        try {
            if (modMillis > 0 && Files.getLastModifiedTime(cachePath).toMillis() != modMillis) return null
            ImageIO.read(cachePath.toFile())?.let { return it }
        } catch (e: Exception) {
            thisLogger().debug("Discarding unreadable thumbnail cache $cachePath: ${e.message}")
        }
        try { Files.deleteIfExists(cachePath) } catch (_: Exception) {}
        return null
    }

    private fun recordDiskWrite(cachePath: Path) {
        synchronized(diskLock) {
            diskBytes = if (diskBytes < 0) getCacheSize() else diskBytes + Files.size(cachePath)
            if (diskBytes > diskBudgetBytes) pruneDiskCache(cachePath)
        }
    }

    private fun pruneDiskCache(keep: Path) {
        val files = Files.list(cacheDir).use { stream ->
            stream.toList().mapNotNull { path ->
                try {
                    path to Files.readAttributes(path, BasicFileAttributes::class.java)
                } catch (_: Exception) {
                    null
                }
            }
        }.filter { it.second.isRegularFile }.sortedBy { it.second.creationTime() }
        var total = files.sumOf { it.second.size() }
        val target = diskBudgetBytes * 3 / 4
        for ((path, attrs) in files) {
            if (total <= target) break
            if (path == keep) continue
            try {
                if (Files.deleteIfExists(path)) total -= attrs.size()
            } catch (_: Exception) {}
        }
        diskBytes = total
    }

    private suspend fun materializeSiblingsInBulk(path: Path) {
        val owner = OpenVfsRegistry.ownerOf(path) ?: return
        if (!owner.prefersBulkMaterialization) return
        val dir = path.parent ?: return
        bulkPrefetches.computeIfAbsent(dir) {
            scope.launch(Dispatchers.IO) {
                try {
                    val images = Files.list(dir).use { s ->
                        s.filter { Files.isRegularFile(it) && isImageFile(it.fileName.toString()) }.toList()
                    }
                    OpenVfsRegistry.materializeAllIfNeeded(images)
                } catch (e: Exception) {
                    thisLogger().debug("Bulk thumbnail materialisation failed for $dir: ${e.message}")
                } finally {
                    bulkPrefetches.remove(dir)
                }
            }
        }.join()
    }

    private suspend fun readSubsampledThumbnail(path: Path, targetSize: Int): BufferedImage? {
        if (isPipeOrDevice(path)) return null
        materializeSiblingsInBulk(path)
        // ImageIO.createImageInputStream goes through java.io.FileInputStream — a sparse-stub
        // file in a lazy VFS would yield zero bytes and no readable thumbnail. Materialise
        // the bytes first; no-op for files outside any VFS or in fully-extracted VFSs.
        OpenVfsRegistry.materializeIfNeeded(path)
        if (path.fileSystem == FileSystems.getDefault()) {
            val stream = try {
                ImageIO.createImageInputStream(path.toFile())
            } catch (_: Exception) {
                return null
            } ?: return null
            return stream.use { readSubsampled(it, targetSize) }
        }
        val input = try {
            Files.newInputStream(path)
        } catch (_: Exception) {
            return null
        }
        return input.use { raw ->
            val stream = ImageIO.createImageInputStream(raw) ?: return null
            stream.use { readSubsampled(it, targetSize) }
        }
    }

    private fun readSubsampled(imageStream: ImageInputStream, targetSize: Int): BufferedImage? {
        val readers = ImageIO.getImageReaders(imageStream)
        if (!readers.hasNext()) return null
        val reader = readers.next()
        try {
            reader.input = imageStream
            val width = reader.getWidth(0)
            val height = reader.getHeight(0)
            val maxDim = maxOf(width, height)

            val param: ImageReadParam = reader.defaultReadParam
            // Two-step downscale: subsample to ~2× the target so the bicubic
            // pass in createScaledThumbnail has enough source data to produce
            // a sharp result. Subsampling alone is a nearest-neighbour pick
            // and produces visible aliasing on photographic content.
            val subsampleTarget = targetSize * 2
            if (maxDim > subsampleTarget) {
                val subsample = maxOf(1, maxDim / subsampleTarget)
                param.setSourceSubsampling(subsample, subsample, 0, 0)
            }

            val subsampled = reader.read(0, param)

            return if (subsampled.width <= targetSize && subsampled.height <= targetSize) {
                subsampled
            } else {
                createScaledThumbnail(subsampled, targetSize)
            }
        } finally {
            reader.dispose()
        }
    }

    private fun createScaledThumbnail(source: BufferedImage, targetSize: Int): BufferedImage {
        val srcW = source.width
        val srcH = source.height
        val scale = targetSize.toDouble() / maxOf(srcW, srcH)
        val dstW = maxOf(1, (srcW * scale).toInt())
        val dstH = maxOf(1, (srcH * scale).toInt())
        // Use the platform's high-quality (multi-step) scaler instead of a single hand-rolled
        // bicubic pass; toBufferedImage gives us back a writable raster for the PNG disk cache.
        return ImageUtil.toBufferedImage(ImageUtil.scaleImage(source, dstW, dstH))
    }

    /**
     * Default-size cache path; kept for [evictDirectory] which doesn't know what
     * size the entry was generated at. Evicting the in-memory entry is enough
     * to force a regeneration; orphaned disk entries will be replaced or wiped
     * on the next manual cache clear.
     */
    internal fun getCachePath(sourcePath: Path): Path? =
        getCachePath(sourcePath, currentSize().cacheSize)

    internal fun getCachePath(sourcePath: Path, cacheSize: Int): Path? {
        return try {
            // Use a hash of the absolute path to avoid filesystem issues with long paths.
            // The cache size is part of the filename so different size presets coexist
            // on disk without colliding, and entries from the old hardcoded 64px layout
            // (which had no size segment) are naturally bypassed.
            val bytes = OpenVfsRegistry.stableIdentity(sourcePath).toByteArray()
            val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
            val hash = digest.take(16).joinToString("") { "%02x".format(it) }
            val name = sourcePath.fileName?.toString() ?: return null
            cacheDir.resolve("$hash-$cacheSize-$name.png")
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Icon backed by a high-resolution thumbnail bitmap. paintIcon scales the
     * underlying [BufferedImage] to a fixed logical display size with bicubic
     * interpolation, so on HiDPI displays the Graphics2D's existing device-scale
     * transform turns the larger source bitmap into a sharp render at physical
     * pixel resolution.
     */
    private class BoundedIconCache(private val budgetBytes: () -> Long) {

        private class Entry(val icon: Icon, val bytes: Long, val stamp: Long)

        private val entries = LinkedHashMap<Path, Entry>(64, 0.75f, true)
        private var totalBytes = 0L
        private var generation = 0L

        @Synchronized
        fun generation(): Long = generation

        @Synchronized
        fun get(path: Path): Icon? = entries[path]?.icon

        @Synchronized
        fun isCurrent(path: Path, stamp: Long): Boolean = entries[path]?.stamp == stamp

        @Synchronized
        fun putIfCurrent(path: Path, icon: Icon, bytes: Long, stamp: Long, expectedGeneration: Long): Boolean {
            if (generation != expectedGeneration) return false
            val existing = entries[path]
            if (existing != null) {
                if (existing.stamp == stamp) return true
                entries.remove(path)
                totalBytes -= existing.bytes
            }
            entries[path] = Entry(icon, bytes, stamp)
            totalBytes += bytes
            val budget = budgetBytes()
            val iterator = entries.entries.iterator()
            while (totalBytes > budget && entries.size > 1 && iterator.hasNext()) {
                val eldest = iterator.next()
                iterator.remove()
                totalBytes -= eldest.value.bytes
            }
            return true
        }

        @Synchronized
        fun removeIf(predicate: (Path) -> Boolean): List<Path> {
            val removed = mutableListOf<Path>()
            val iterator = entries.entries.iterator()
            while (iterator.hasNext()) {
                val entry = iterator.next()
                if (predicate(entry.key)) {
                    iterator.remove()
                    totalBytes -= entry.value.bytes
                    removed.add(entry.key)
                }
            }
            return removed
        }

        @Synchronized
        fun clear() {
            entries.clear()
            totalBytes = 0L
            generation++
        }
    }

    private class HighQualityImageIcon(
        private val image: BufferedImage,
        maxLogicalSize: Int,
    ) : Icon {

        val retainedBytes: Long = image.width.toLong() * image.height * 4

        private val displayW: Int
        private val displayH: Int

        init {
            val maxDim = maxOf(image.width, image.height)
            if (maxDim <= maxLogicalSize) {
                displayW = image.width
                displayH = image.height
            } else {
                val scale = maxLogicalSize.toDouble() / maxDim
                displayW = maxOf(1, (image.width * scale).toInt())
                displayH = maxOf(1, (image.height * scale).toInt())
            }
        }

        override fun getIconWidth(): Int = displayW
        override fun getIconHeight(): Int = displayH

        override fun paintIcon(c: Component?, g: Graphics, x: Int, y: Int) {
            val g2 = g.create() as Graphics2D
            try {
                g2.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC)
                g2.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY)
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                g2.drawImage(image, x, y, displayW, displayH, null)
            } finally {
                g2.dispose()
            }
        }
    }

    companion object {
        private const val CACHE_DIR_NAME = "turtle-commander-thumbnails"
        private const val MAX_CONCURRENT_LOADS = 4
        private const val DEFAULT_MEMORY_BUDGET_BYTES = 128L * 1024 * 1024
        private const val MAX_UNDECODABLE_ENTRIES = 4096
        private const val DEFAULT_DISK_BUDGET_BYTES = 256L * 1024 * 1024

        private val IMAGE_EXTENSIONS = setOf(
            "png", "jpg", "jpeg", "gif", "bmp", "webp", "ico", "tif", "tiff",
        )

        fun isImageFile(name: String): Boolean {
            val ext = name.substringAfterLast('.', "").lowercase()
            return ext in IMAGE_EXTENSIONS
        }

        fun getInstance(): ThumbnailCache =
            ApplicationManager.getApplication().getService(ThumbnailCache::class.java)
    }
}
