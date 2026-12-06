package io.github.jhspetersson.turtlecommander.vfs

import java.nio.file.Path
import java.nio.file.attribute.FileTime

internal class RecordedEntries<M> {

    val metadata = mutableMapOf<String, M>()
    val times = mutableMapOf<String, FileTime>()
    val hardLinks = HardLinkGroups()
    val unresolvedSymlinks = linkedMapOf<String, String>()

    fun clear() {
        metadata.clear()
        times.clear()
        hardLinks.clear()
        unresolvedSymlinks.clear()
    }

    fun rename(oldName: String, newName: String) {
        metadata.renameEntryKeys(oldName, newName)
        times.renameEntryKeys(oldName, newName)
        hardLinks.rename(oldName, newName)
        unresolvedSymlinks.renameEntryKeys(oldName, newName)
    }

    fun hardLinkSets(root: Path): Collection<Set<String>> =
        hardLinks.linkSets(root).entries.groupBy({ it.value }, { it.key }).values.map { it.toSet() }
}
