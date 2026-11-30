package io.github.jhspetersson.turtlecommander.integration

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import io.github.jhspetersson.turtlecommander.dialog.FileSearchCriteria
import io.github.jhspetersson.turtlecommander.dialog.NamePatternMode
import io.github.jhspetersson.turtlecommander.service.FileSearchService
import java.nio.charset.Charset
import java.nio.file.Files
import java.nio.file.Path

class ContentSearchFileKindsIntegrationTest : BasePlatformTestCase() {

    private lateinit var dir: Path

    override fun setUp() {
        super.setUp()
        dir = Files.createTempDirectory("turtle-test-content-search-kinds-")
    }

    override fun tearDown() {
        try {
            dir.toFile().deleteRecursively()
        } finally {
            super.tearDown()
        }
    }

    private fun found(pattern: String): Set<String> {
        val criteria = FileSearchCriteria(
            rootPath = dir,
            namePattern = null,
            namePatternMode = NamePatternMode.GLOB,
            contentPattern = pattern,
            sizeFilter = null,
            creationDateFilter = null,
            modificationDateFilter = null,
        )
        val names = mutableSetOf<String>()
        FileSearchService(criteria).search({ names.add(it.name) }, { false }, { _, _ -> })
        return names
    }

    fun testFilesOfUnknownTypeAreSearched() {
        Files.writeString(dir.resolve("server.log.1"), "first\nneedle here\n")
        Files.writeString(dir.resolve("notes.zzunknown"), "needle")
        Files.writeString(dir.resolve("README"), "a needle")
        Files.writeString(dir.resolve("plain.txt"), "needle")

        assertEquals(setOf("server.log.1", "notes.zzunknown", "README", "plain.txt"), found("needle"))
    }

    fun testAFileThatIsNotUtf8IsStillSearched() {
        Files.write(dir.resolve("latin.txt"), "café au lait\nthe needle\n".toByteArray(Charsets.ISO_8859_1))

        assertEquals(setOf("latin.txt"), found("needle"))
    }

    fun testTextInTheSystemEncodingIsFound() {
        val native = Charset.forName(System.getProperty("native.encoding") ?: "UTF-8")
        val word = "été"
        if (native == Charsets.UTF_8 || !native.newEncoder().canEncode(word)) return
        Files.write(dir.resolve("native.txt"), "un $word chaud".toByteArray(native))

        assertEquals(setOf("native.txt"), found(word))
    }

    fun testUtf16WithAByteOrderMarkIsSearched() {
        Files.write(dir.resolve("le.txt"), byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + "the needle".toByteArray(Charsets.UTF_16LE))
        Files.write(dir.resolve("be.txt"), byteArrayOf(0xFE.toByte(), 0xFF.toByte()) + "the needle".toByteArray(Charsets.UTF_16BE))

        assertEquals(setOf("le.txt", "be.txt"), found("needle"))
    }

    fun testBinaryContentIsSkipped() {
        Files.write(dir.resolve("blob.zzunknown"), byteArrayOf(1, 2, 0, 3) + "needle".toByteArray())
        Files.write(dir.resolve("picture.png"), "needle".toByteArray())

        assertEquals(emptySet<String>(), found("needle"))
    }
}
