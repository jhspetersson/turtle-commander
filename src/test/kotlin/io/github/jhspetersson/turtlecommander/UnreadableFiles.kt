package io.github.jhspetersson.turtlecommander

import org.junit.Assume.assumeTrue
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption

fun makeUnreadableOrSkip(file: Path): AutoCloseable {
    try {
        val previous = Files.getPosixFilePermissions(file)
        Files.setPosixFilePermissions(file, emptySet())
        val restore = AutoCloseable { Files.setPosixFilePermissions(file, previous) }
        if (runCatching { Files.newInputStream(file).use { it.read() } }.isSuccess) {
            restore.close()
            assumeTrue("file stays readable without permissions (running as root?)", false)
        }
        return restore
    } catch (_: UnsupportedOperationException) {
    }
    val channel = FileChannel.open(file, StandardOpenOption.READ, StandardOpenOption.WRITE)
    val lock = channel.lock()
    val release = AutoCloseable {
        lock.release()
        channel.close()
    }
    if (runCatching { Files.newInputStream(file).use { it.read() } }.isSuccess) {
        release.close()
        assumeTrue("cannot make a file unreadable on this host", false)
    }
    return release
}
