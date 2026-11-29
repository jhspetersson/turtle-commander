package io.github.jhspetersson.turtlecommander.ui

import com.intellij.openapi.application.EDT
import io.github.jhspetersson.turtlecommander.dialog.ChangeTimestampsDialog
import io.github.jhspetersson.turtlecommander.model.FileEntry
import io.github.jhspetersson.turtlecommander.operation.FileTimestamps
import io.github.jhspetersson.turtlecommander.operation.FileTimestampsOperation
import io.github.jhspetersson.turtlecommander.operation.TimestampRequest
import io.github.jhspetersson.turtlecommander.util.fileErrorMessage
import io.github.jhspetersson.turtlecommander.vfs.OpenVfsRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.withContext
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.util.Collections

private fun FileTab.promptTimestampChange(
    entries: List<FileEntry>,
    current: FileTimestamps?,
    insideArchive: Boolean,
): TimestampRequest? {
    val dialog = ChangeTimestampsDialog(
        project,
        entries,
        current,
        creationEditable = !insideArchive && FileTimestampsOperation.creationTimeEditable(entries[0].path),
        accessEditable = !insideArchive,
    )
    return if (dialog.showAndGet()) dialog.result else null
}

internal fun FileTab.performChangeTimestamps(): Job? {
    val entries = getSelectedEntries().filter { !it.isParentLink }
    if (entries.isEmpty()) return null
    val vfs = currentVfs
    if (vfs != null && vfs.isReadOnly) {
        fileErrorNotification("Cannot change timestamps inside a read-only archive")
        return null
    }
    val insideArchive = vfs != null
    val directory = currentPath
    return fileOps.launch {
        val current = if (entries.size == 1) {
            withContext(Dispatchers.IO) { runCatching { FileTimestampsOperation.read(entries[0].path) }.getOrNull() }
        } else null
        val request = withContext(Dispatchers.EDT) {
            (timestampPrompt ?: ::promptTimestampChange)(entries, current, insideArchive)
        } ?: return@launch
        if (request.change.isEmpty) return@launch
        val failures = Collections.synchronizedList(mutableListOf<Pair<Path, Exception>>())
        val change: suspend () -> Unit = {
            withContext(Dispatchers.IO) {
                val targets = FileTimestampsOperation.targets(
                    entries.map { it.path },
                    request.includeContents,
                    includeDirectories = !insideArchive,
                ) { path, error -> failures.add(path to error) }
                if (insideArchive) {
                    OpenVfsRegistry.materializeAllIfNeeded(
                        targets.filter { Files.isRegularFile(it, LinkOption.NOFOLLOW_LINKS) },
                    )
                }
                FileTimestampsOperation.applyAll(targets, request.change) { path, error -> failures.add(path to error) }
            }
            fileOps.invalidateListingCache(directory)
            if (request.includeContents) {
                entries.filter { it.isDirectory }.forEach { fileOps.invalidateListingCacheUnder(it.path) }
            }
        }
        try {
            if (insideArchive) {
                changeArchiveAndRelist(selectName = entries[0].name, change = change)
            } else {
                change()
                if (currentVfs == null && currentPath == directory) navigateTo(directory, selectName = entries[0].name)
            }
        } catch (e: IOException) {
            fileErrorNotification("Failed to change timestamps: ${fileErrorMessage(e)}")
            return@launch
        }
        if (failures.isNotEmpty()) {
            val (path, error) = failures[0]
            val more = if (failures.size > 1) " (and ${failures.size - 1} more)" else ""
            fileErrorNotification("Could not change timestamps of \"${path.fileName}\"$more: ${fileErrorMessage(error)}")
        }
    }
}
