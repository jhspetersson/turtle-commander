package io.github.jhspetersson.turtlecommander.operation

import com.intellij.openapi.util.SystemInfo
import io.github.jhspetersson.turtlecommander.util.fileErrorMessage
import io.github.jhspetersson.turtlecommander.vfs.OpenVfsRegistry
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.util.Arrays
import java.util.concurrent.CancellationException
import kotlin.math.abs

internal enum class SyncState { LEFT_ONLY, RIGHT_ONLY, LEFT_NEWER, RIGHT_NEWER, DIFFERENT, EQUAL, CONFLICT }

internal enum class SyncAction { COPY_TO_RIGHT, COPY_TO_LEFT, NONE }

internal data class SyncFile(val path: Path, val size: Long, val modified: FileTime)

internal data class SyncItem(
    val relativePath: String,
    val left: SyncFile?,
    val right: SyncFile?,
    val state: SyncState,
) {
    val defaultAction: SyncAction
        get() = when (state) {
            SyncState.LEFT_ONLY, SyncState.LEFT_NEWER -> SyncAction.COPY_TO_RIGHT
            SyncState.RIGHT_ONLY, SyncState.RIGHT_NEWER -> SyncAction.COPY_TO_LEFT
            SyncState.DIFFERENT, SyncState.EQUAL, SyncState.CONFLICT -> SyncAction.NONE
        }
}

internal data class CompareOptions(
    val subfolders: Boolean = true,
    val byContent: Boolean = false,
    val ignoreDate: Boolean = false,
)

internal class DirectoryComparison(val items: List<SyncItem>, val problems: List<String>)

internal class SyncCopy(val source: SyncFile, val target: Path, val replaced: SyncFile?)

internal const val SYNC_TIME_TOLERANCE_MILLIS = 2000L

internal fun foldsCaseBetween(left: Path, right: Path): Boolean {
    val local = FileSystems.getDefault()
    return !SystemInfo.isFileSystemCaseSensitive && (left.fileSystem == local || right.fileSystem == local)
}

internal fun resolveRelative(root: Path, relativePath: String): Path =
    relativePath.split('/').filter { it.isNotEmpty() }.fold(root) { path, name -> path.resolve(name) }

internal fun compareDirectories(
    left: Path,
    right: Path,
    options: CompareOptions = CompareOptions(),
    foldCase: Boolean = foldsCaseBetween(left, right),
    checkCanceled: () -> Unit = {},
): DirectoryComparison {
    val walk = ComparisonWalk(options, foldCase, checkCanceled)
    walk.compare(left, right, "")
    return DirectoryComparison(walk.items, walk.problems)
}

private class Child(val name: String, val path: Path, val file: SyncFile?)

private class Listing(val children: Map<String, Child>, val clashes: List<Child>)

private class ComparisonWalk(
    private val options: CompareOptions,
    private val foldCase: Boolean,
    private val checkCanceled: () -> Unit,
) {
    val items = mutableListOf<SyncItem>()
    val problems = mutableListOf<String>()

    private val nameOrder = compareBy<String, String>(String.CASE_INSENSITIVE_ORDER) { it }.thenBy { it }

    fun compare(left: Path?, right: Path?, prefix: String) {
        checkCanceled()
        val leftListing = if (left == null) EMPTY else list(left, prefix) ?: return
        val rightListing = if (right == null) EMPTY else list(right, prefix) ?: return
        val keys = (leftListing.children.keys + rightListing.children.keys).sortedWith(
            Comparator { a, b ->
                nameOrder.compare(
                    (leftListing.children[a] ?: rightListing.children.getValue(a)).name,
                    (leftListing.children[b] ?: rightListing.children.getValue(b)).name,
                )
            },
        )
        val folders = mutableListOf<Triple<String, Child?, Child?>>()
        for (key in keys) {
            checkCanceled()
            val l = leftListing.children[key]
            val r = rightListing.children[key]
            val relative = prefix + (l ?: r)!!.name
            when {
                l?.file != null && r?.file != null -> items += SyncItem(relative, l.file, r.file, stateOf(l.file, r.file, relative))
                l?.file != null && r == null -> items += SyncItem(relative, l.file, null, SyncState.LEFT_ONLY)
                r?.file != null && l == null -> items += SyncItem(relative, null, r.file, SyncState.RIGHT_ONLY)
                l?.file != null || r?.file != null -> items += SyncItem(relative, l?.file, r?.file, SyncState.CONFLICT)
                else -> folders += Triple(relative, l, r)
            }
        }
        for (clash in leftListing.clashes) items += SyncItem(prefix + clash.name, clash.file, null, SyncState.CONFLICT)
        for (clash in rightListing.clashes) items += SyncItem(prefix + clash.name, null, clash.file, SyncState.CONFLICT)
        if (!options.subfolders) return
        for ((relative, l, r) in folders) compare(l?.path, r?.path, "$relative/")
    }

    private fun list(directory: Path, prefix: String): Listing? = try {
        val children = LinkedHashMap<String, Child>()
        val clashes = mutableListOf<Child>()
        Files.newDirectoryStream(directory).use { stream ->
            for (path in stream) {
                checkCanceled()
                val child = childOf(path) ?: continue
                val key = if (foldCase) child.name.lowercase() else child.name
                if (children.putIfAbsent(key, child) != null && child.file != null) clashes += child
            }
        }
        Listing(children, clashes)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        problems += "Cannot list ${prefix.ifEmpty { directory.toString() }}: ${fileErrorMessage(e)}"
        null
    }

    private fun childOf(path: Path): Child? {
        val name = path.fileName?.toString() ?: return null
        val own = runCatching { Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS) }
            .getOrNull() ?: return null
        return when {
            own.isSymbolicLink -> {
                val target = runCatching { Files.readAttributes(path, BasicFileAttributes::class.java) }.getOrNull()
                if (target?.isRegularFile == true) Child(name, path, SyncFile(path, target.size(), target.lastModifiedTime())) else null
            }
            own.isDirectory -> if (own.isOther) null else Child(name, path, null)
            own.isRegularFile -> Child(name, path, SyncFile(path, own.size(), own.lastModifiedTime()))
            else -> null
        }
    }

    private fun stateOf(left: SyncFile, right: SyncFile, relative: String): SyncState {
        val unlessDated = when {
            left.size != right.size -> SyncState.DIFFERENT
            !options.byContent -> SyncState.EQUAL
            sameContent(left, right, relative) -> return SyncState.EQUAL
            else -> SyncState.DIFFERENT
        }
        if (options.ignoreDate) return unlessDated
        val ahead = left.modified.toMillis() - right.modified.toMillis()
        return when {
            abs(ahead) <= SYNC_TIME_TOLERANCE_MILLIS -> unlessDated
            ahead > 0 -> SyncState.LEFT_NEWER
            else -> SyncState.RIGHT_NEWER
        }
    }

    private fun sameContent(left: SyncFile, right: SyncFile, relative: String): Boolean = try {
        OpenVfsRegistry.materializeIfNeeded(left.path)
        OpenVfsRegistry.materializeIfNeeded(right.path)
        Files.newInputStream(left.path).use { a ->
            Files.newInputStream(right.path).use { b ->
                val first = ByteArray(CONTENT_BUFFER)
                val second = ByteArray(CONTENT_BUFFER)
                var same = true
                while (same) {
                    checkCanceled()
                    val read = a.readNBytes(first, 0, CONTENT_BUFFER)
                    val other = b.readNBytes(second, 0, CONTENT_BUFFER)
                    same = read == other && Arrays.equals(first, 0, read, second, 0, read)
                    if (read < CONTENT_BUFFER) break
                }
                same
            }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        problems += "Cannot read $relative: ${fileErrorMessage(e)}"
        false
    }

    private companion object {
        const val CONTENT_BUFFER = 64 * 1024
        val EMPTY = Listing(emptyMap(), emptyList())
    }
}
