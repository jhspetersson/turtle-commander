package io.github.jhspetersson.turtlecommander.service

import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path

class TargetInsideSourceTest {

    private val dir: Path = Files.createTempDirectory("turtle-target-inside-source-")

    @After
    fun cleanup() {
        dir.toFile().deleteRecursively()
    }

    private fun zipWith(name: String, entry: String): Path {
        val zip = dir.resolve(name)
        FileSystems.newFileSystem(zip, mapOf("create" to "true")).use { fs ->
            Files.writeString(fs.getPath(entry), "x")
        }
        return zip
    }

    @Test
    fun `an entry of one zip is not inside the entry with the same name in another zip`() {
        FileSystems.newFileSystem(zipWith("one.zip", "a.txt")).use { one ->
            FileSystems.newFileSystem(zipWith("two.zip", "b.txt")).use { two ->
                assertFalse(targetIsInsideSource(one.getPath("/a.txt"), two.getPath("/a.txt")))
                assertFalse(targetIsInsideSource(one.getPath("/"), two.getPath("/a.txt")))
            }
        }
    }

    @Test
    fun `a folder still holds its own descendants`() {
        val folder = Files.createDirectories(dir.resolve("folder"))

        assertTrue(targetIsInsideSource(folder, folder.resolve("below/deeper")))
        assertFalse(targetIsInsideSource(folder, dir.resolve("folder2")))
    }
}
