package io.github.jhspetersson.turtlecommander.ui

import com.intellij.openapi.application.EDT
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.vfs.VfsUtil
import io.github.jhspetersson.turtlecommander.model.FileEntry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.LinkOption
import java.nio.file.Path

internal class RenameIntoPath(
    val source: Path,
    val target: Path,
    val newDirectories: List<Path>,
)

internal fun resolveRenameDestination(source: Path, text: String): Path? {
    val parent = source.parent ?: return null
    val relative = try {
        parent.fileSystem.getPath(text)
    } catch (_: InvalidPathException) {
        return null
    }
    if (relative.isAbsolute || relative.root != null) return null
    val last = relative.fileName?.toString() ?: return null
    if (last == "." || last == "..") return null
    val target = parent.resolve(relative).normalize()
    if (target.fileName == null || target.parent == null) return null
    if (target.parent == parent || target.startsWith(source)) return null
    return target
}

internal fun planRenameIntoPath(source: Path, target: Path): RenameIntoPath {
    val missing = mutableListOf<Path>()
    var directory: Path? = target.parent
    while (directory != null && !Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) {
        missing.add(0, directory)
        directory = directory.parent
    }
    if (directory != null && !Files.isDirectory(directory)) {
        throw IOException("\"$directory\" is not a directory")
    }
    return RenameIntoPath(source, target, missing)
}

internal fun showRenameIntoPathDialog(project: Project, plan: RenameIntoPath): Boolean {
    val message = buildString {
        append("Move \"").append(plan.source.fileName).append("\" to \"").append(plan.target).append("\"?")
        append("\n\nThese directories will be created:")
        for (directory in plan.newDirectories) append("\n").append(directory)
    }
    return Messages.showYesNoDialog(project, message, "Rename", Messages.getQuestionIcon()) == Messages.YES
}

internal suspend fun FileTab.renameIntoPath(entry: FileEntry, target: Path) {
    val plan = withContext(Dispatchers.IO) {
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            throw IOException("\"$target\" already exists")
        }
        planRenameIntoPath(entry.path, target)
    }
    if (plan.newDirectories.isNotEmpty() && !withContext(Dispatchers.EDT) { confirmRenameIntoPath(plan) }) return
    val existingAncestor = plan.newDirectories.firstOrNull()?.parent ?: target.parent
    withContext(Dispatchers.IO) {
        Files.createDirectories(target.parent)
        Files.move(entry.path, target)
    }
    val touched = listOfNotNull(entry.path.parent, existingAncestor, target.parent)
    touched.forEach { fileOps.invalidateListingCache(it) }
    VfsUtil.markDirtyAndRefresh(true, true, true, *touched.map { it.toFile() }.toTypedArray())
    val shown = if (target.startsWith(currentPath)) currentPath.relativize(target).getName(0).toString() else null
    navigateTo(currentPath, selectName = shown)
}
