package io.github.jhspetersson.turtlecommander.integration

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import io.github.jhspetersson.turtlecommander.dialog.FileSearchCriteria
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
            for (name in listOf("docs/a.txt", "docs/deep/c.txt", "other/b.txt")) {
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

    private fun criteriaChosen(initialRoot: Path, shownRoot: String, typed: String? = null): FileSearchCriteria {
        val dialog = FileSearchDialog(project, initialRoot, shownRoot = shownRoot)
        try {
            assertEquals(shownRoot, dialog.rootField.text)
            if (typed != null) dialog.rootField.text = typed
            assertNull(dialog.doValidate())
            return dialog.getCriteria()
        } finally {
            dialog.close(0)
        }
    }

    private val shownDocs: String get() = listOf(dir.resolve("data.zip").toString(), "docs").joinToString(java.io.File.separator)

    fun testTheDialogShowsTheArchivePathAndKeepsTheRoot() {
        val docs = zipFs.getPath("/docs")

        val criteria = criteriaChosen(docs, shownDocs)

        assertEquals(docs, criteria.rootPath)
        assertEquals(shownDocs, criteria.shownRoot)
        assertEquals(shownDocs + java.io.File.separator + "a.txt", criteria.shownPath(zipFs.getPath("/docs/a.txt")))
        assertEquals(shownDocs, criteria.shownPath(docs))
        assertEquals("/other/b.txt", criteria.shownPath(zipFs.getPath("/other/b.txt")))
    }

    fun testAFolderTypedBelowTheShownArchivePathIsFoundInTheArchive() {
        val typed = shownDocs + java.io.File.separator + "deep"

        val criteria = criteriaChosen(zipFs.getPath("/docs"), shownDocs, typed)

        assertEquals(zipFs.getPath("/docs/deep"), criteria.rootPath)
        assertEquals(typed + java.io.File.separator + "c.txt", criteria.shownPath(zipFs.getPath("/docs/deep/c.txt")))
    }

    fun testARealFolderTypedOverTheShownArchivePathDropsIt() {
        val criteria = criteriaChosen(zipFs.getPath("/docs"), shownDocs, dir.toString())

        assertEquals(dir, criteria.rootPath)
        assertNull(criteria.shownRoot)
    }

    fun testEditingASearchKeepsTheShownArchivePath() {
        val first = criteriaChosen(zipFs.getPath("/docs"), shownDocs)
        val dialog = FileSearchDialog(project, first.rootPath, first)
        try {
            assertEquals(shownDocs, dialog.rootField.text)
            assertEquals(shownDocs, dialog.getCriteria().shownRoot)
        } finally {
            dialog.close(0)
        }
    }
}
