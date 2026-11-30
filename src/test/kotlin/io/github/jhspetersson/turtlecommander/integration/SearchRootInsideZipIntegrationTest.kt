package io.github.jhspetersson.turtlecommander.integration

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import io.github.jhspetersson.turtlecommander.dialog.FileSearchDialog
import java.nio.file.FileSystem
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class SearchRootInsideZipIntegrationTest : BasePlatformTestCase() {

    private lateinit var dir: Path
    private lateinit var zipFs: FileSystem

    override fun setUp() {
        super.setUp()
        dir = Files.createTempDirectory("turtle-test-search-root-zip-")
        val zip = dir.resolve("data.zip")
        ZipOutputStream(Files.newOutputStream(zip)).use { out ->
            for (name in listOf("docs/a.txt", "other/b.txt")) {
                out.putNextEntry(ZipEntry(name))
                out.write("x".toByteArray())
                out.closeEntry()
            }
        }
        zipFs = FileSystems.newFileSystem(zip)
    }

    override fun tearDown() {
        try {
            zipFs.close()
            dir.toFile().deleteRecursively()
        } finally {
            super.tearDown()
        }
    }

    private fun rootChosen(initialRoot: Path, typed: String? = null): Path {
        val dialog = FileSearchDialog(project, initialRoot)
        try {
            if (typed != null) dialog.rootField.text = typed
            assertNull(dialog.doValidate())
            return dialog.getCriteria().rootPath
        } finally {
            dialog.close(0)
        }
    }

    fun testTheRootStaysInsideTheZip() {
        val docs = zipFs.getPath("/docs")

        val root = rootChosen(docs)

        assertSame(zipFs, root.fileSystem)
        assertEquals(docs, root)
    }

    fun testAnotherFolderOfTheZipCanBeTyped() {
        val root = rootChosen(zipFs.getPath("/docs"), "/other")

        assertEquals(zipFs.getPath("/other"), root)
    }

    fun testARealFolderTypedInsideAZipIsUsed() {
        val root = rootChosen(zipFs.getPath("/docs"), dir.toString())

        assertEquals(dir, root)
    }

    fun testALocalRootIsUnchanged() {
        assertEquals(dir, rootChosen(dir))
    }
}
