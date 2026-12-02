package io.github.jhspetersson.turtlecommander.vfs

import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

internal class HardLinkGroups {

    class LinkSet {
        var size = 0
        var written = 0
        var firstName: String? = null
        var inode = 0L
    }

    private val groupByName = mutableMapOf<String, Int>()
    private var lastGroup = 0

    fun clear() {
        groupByName.clear()
    }

    fun record(name: String, linkedTo: String) {
        val group = groupByName[linkedTo] ?: groupByName[name] ?: ++lastGroup
        groupByName[linkedTo] = group
        groupByName[name] = group
    }

    fun rename(oldName: String, newName: String) {
        groupByName.renameEntryKeys(oldName, newName)
    }

    fun linkSets(root: Path): Map<String, LinkSet> {
        val result = HashMap<String, LinkSet>()
        val namesByGroup = groupByName.entries.groupBy({ it.value }, { it.key })
        for (names in namesByGroup.values) {
            val sets = mutableListOf<Pair<Path, LinkSet>>()
            for (name in names) {
                val path = root.resolve(name)
                if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) continue
                val set = sets.firstOrNull { (member, _) -> runCatching { Files.isSameFile(member, path) }.getOrDefault(false) }?.second
                    ?: LinkSet().also { sets += path to it }
                set.size++
                result[name] = set
            }
        }
        result.values.removeIf { it.size < 2 }
        return result
    }
}
