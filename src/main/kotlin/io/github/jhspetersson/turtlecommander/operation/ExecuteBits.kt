package io.github.jhspetersson.turtlecommander.operation

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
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
        known[path]?.takeIf { clock() - it.at < keepMillis }?.let { return it.executable }
        val answer = CompletableFuture<Boolean>()
        if (pending.putIfAbsent(path, answer) != null) return false
        probes.execute {
            val executable = runCatching { probe(path) }.getOrDefault(false)
            if (known.size > MAX_KNOWN) known.clear()
            known[path] = Known(executable, clock())
            pending.remove(path, answer)
            answer.complete(executable)
        }
        return try {
            answer.get(waitMillis, TimeUnit.MILLISECONDS)
        } catch (_: Exception) {
            false
        }
    }

    companion object {
        private const val MAX_KNOWN = 512
        private val probes = Executors.newCachedThreadPool { task ->
            Thread(task, "turtle-execute-bit").apply { isDaemon = true }
        }
        val shared = ExecuteBits()
    }
}
