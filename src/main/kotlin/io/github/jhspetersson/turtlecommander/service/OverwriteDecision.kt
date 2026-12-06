package io.github.jhspetersson.turtlecommander.service

import java.nio.file.Files
import java.nio.file.Path

internal enum class TargetAction { OVERWRITE, SKIP, CANCEL }

internal class PolicyHolder(var policy: OverwritePolicy)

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
