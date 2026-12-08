package io.github.jhspetersson.turtlecommander.util

import java.nio.file.Path

internal fun shownSeparator(shown: String): String = if (shown.contains('\\')) "\\" else "/"

internal fun shownParentOf(shown: String): String = shown.substringBeforeLast(shownSeparator(shown), "")

internal fun namesBelow(root: Path, path: Path): List<String>? = runCatching {
    path.takeIf { it.startsWith(root) }?.let { below -> root.relativize(below).map { it.toString() }.filter { it.isNotEmpty() } }
}.getOrNull()

internal fun joinShownPath(shown: String, names: List<String>): String {
    if (names.isEmpty()) return shown
    val separator = shownSeparator(shown)
    return shown.trimEnd('/', '\\') + separator + names.joinToString(separator)
}

internal fun namesTypedBelow(shown: String, text: String): List<String>? {
    val root = shown.trimEnd('/', '\\')
    if (text.length <= root.length || !text.startsWith(root)) return null
    if (text[root.length] != '/' && text[root.length] != '\\') return null
    return text.substring(root.length).split('/', '\\').filter { it.isNotEmpty() }
}
