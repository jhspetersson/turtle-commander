package io.github.jhspetersson.turtlecommander.operation

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

class ExecuteBits(
    private val probe: (Path) -> Boolean = { Files.isExecutable(it) },
    private val waitMillis: Long = 50,
    private val keepMillis: Long = 5_000,
    private val clock: () -> Long = System::currentTimeMillis,
) {

    private class Known(val executable: Boolean, val at: Long)

    private val known = ConcurrentHashMap<Path, Known>()
    private val pending = ConcurrentHashMap<Path, CompletableFuture<Boolean>>()

    fun isExecutable(path: Path): Boolean {
        val now = clock()
        known[path]?.takeIf { now - it.at < keepMillis }?.let { return it.executable }
        var started = false
        val answer = pending.computeIfAbsent(path) {
            started = true
            CompletableFuture.supplyAsync { runCatching { probe(path) }.getOrDefault(false) }.whenComplete { executable, _ ->
                if (known.size > MAX_KNOWN) known.clear()
                known[path] = Known(executable == true, clock())
                pending.remove(path)
            }
        }
        if (!started && !answer.isDone) return false
        return try {
            answer.get(waitMillis, TimeUnit.MILLISECONDS)
        } catch (_: Exception) {
            false
        }
    }

    companion object {
        private const val MAX_KNOWN = 512
        val shared = ExecuteBits()
    }
}
