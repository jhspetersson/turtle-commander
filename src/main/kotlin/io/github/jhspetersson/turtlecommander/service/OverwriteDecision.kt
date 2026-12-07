package io.github.jhspetersson.turtlecommander.service

import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

internal enum class TargetAction { OVERWRITE, SKIP, CANCEL }

internal class PolicyHolder(var policy: OverwritePolicy) {
    val batch = BatchTargets()
}

internal class BatchTargets {
    private val files = HashSet<Path>()
    private val trees = HashSet<Path>()

    fun wrote(target: Path) {
        files.add(keyOf(target))
    }

    fun wroteTree(target: Path) {
        trees.add(keyOf(target))
    }

    fun refuseTakenTarget(source: Path, target: Path) {
        val key = keyOf(target)
        val cameWithAFolder = generateSequence(key.parent) { it.parent }.any { it in trees } &&
            Files.exists(target, LinkOption.NOFOLLOW_LINKS)
        if (key in files || cameWithAFolder) {
            throw IOException("\"${source.fileName}\" would replace a file of the same name transferred earlier in this operation")
        }
    }

    private fun keyOf(target: Path): Path = target.toAbsolutePath().normalize()
}

internal suspend fun resolveOverwriteAction(
    source: Path?,
    target: Path,
    holder: PolicyHolder,
    onOverwriteConfirm: suspend (Path) -> OverwriteResponse,
): TargetAction = when (holder.policy) {
    OverwritePolicy.OVERWRITE_ALL -> TargetAction.OVERWRITE
    OverwritePolicy.SKIP_ALL -> TargetAction.SKIP
    OverwritePolicy.IF_OLDER -> ifOlderAction(source, target)
    OverwritePolicy.ASK -> when (onOverwriteConfirm(target)) {
        OverwriteResponse.OVERWRITE -> TargetAction.OVERWRITE
        OverwriteResponse.SKIP -> TargetAction.SKIP
        OverwriteResponse.OVERWRITE_ALL -> {
            holder.policy = OverwritePolicy.OVERWRITE_ALL
            TargetAction.OVERWRITE
        }
        OverwriteResponse.SKIP_ALL -> {
            holder.policy = OverwritePolicy.SKIP_ALL
            TargetAction.SKIP
        }
        OverwriteResponse.OVERWRITE_IF_OLDER -> ifOlderAction(source, target)
        OverwriteResponse.OVERWRITE_ALL_IF_OLDER -> {
            holder.policy = OverwritePolicy.IF_OLDER
            ifOlderAction(source, target)
        }
        OverwriteResponse.CANCEL -> TargetAction.CANCEL
    }
}

private fun ifOlderAction(source: Path?, target: Path): TargetAction {
    if (source == null) return TargetAction.SKIP
    val sourceNewer = try {
        Files.getLastModifiedTime(source) > Files.getLastModifiedTime(target)
    } catch (_: Exception) {
        true
    }
    return if (sourceNewer) TargetAction.OVERWRITE else TargetAction.SKIP
}
