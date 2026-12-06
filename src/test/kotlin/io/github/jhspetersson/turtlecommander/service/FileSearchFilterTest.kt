package io.github.jhspetersson.turtlecommander.service
import io.github.jhspetersson.turtlecommander.model.FileEntry
import io.github.jhspetersson.turtlecommander.dialog.FileSearchCriteria
import io.github.jhspetersson.turtlecommander.dialog.DateFilter
import io.github.jhspetersson.turtlecommander.dialog.DateFilterMode
import io.github.jhspetersson.turtlecommander.dialog.NamePatternMode
import io.github.jhspetersson.turtlecommander.dialog.ResultKind
import io.github.jhspetersson.turtlecommander.dialog.SizeFilter
import io.github.jhspetersson.turtlecommander.dialog.SizeFilterMode
import io.github.jhspetersson.turtlecommander.dialog.SymlinkSearchFilter

import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path

class FileSearchFilterTest {

    private val tempDirs = mutableListOf<Path>()

    @After
    fun cleanup() {
        for (dir in tempDirs.reversed()) {
            Files.walk(dir).sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
        }
    }

    private fun createTempDir(): Path {
        val dir = Files.createTempDirectory("search-test-")
        tempDirs.add(dir)
        return dir
    }

    private fun search(criteria: FileSearchCriteria): List<FileEntry> {
        val results = mutableListOf<FileEntry>()
        val service = FileSearchService(criteria)
        service.search(
            onResult = { results.add(it) },
            isCancelled = { false },
            onProgress = { _, _ -> },
        )
        return results
    }

    @Test
    fun `content search stops inside a file once cancelled`() {
        val dir = createTempDir()
        val lines = List(20_000) { "filler" } + "needle"
        Files.write(dir.resolve("big.txt"), lines)
        val criteria = FileSearchCriteria(
            rootPath = dir,
            namePattern = null,
            namePatternMode = NamePatternMode.GLOB,
            contentPattern = "needle",
            sizeFilter = null,
            creationDateFilter = null,
            modificationDateFilter = null,
        )
        val polls = java.util.concurrent.atomic.AtomicInteger()
        val results = mutableListOf<FileEntry>()
        FileSearchService(criteria).search(
            onResult = { results.add(it) },
            isCancelled = { polls.incrementAndGet() > 2 },
            onProgress = { _, _ -> },
        )
        assertTrue(results.isEmpty())
    }

    @Test
    fun `search through a symlinked root finds the files beneath it`() {
        val dir = createTempDir()
        val real = Files.createDirectories(dir.resolve("real"))
        Files.writeString(real.resolve("top.txt"), "x")
        Files.writeString(Files.createDirectories(real.resolve("sub")).resolve("deep.txt"), "x")
        val link = dir.resolve("link")
        val created = runCatching { Files.createSymbolicLink(link, real) }
        assumeTrue("symlinks not creatable here: ${created.exceptionOrNull()?.message}", created.isSuccess)

        val results = search(FileSearchCriteria(
            rootPath = link,
            namePattern = "*.txt",
            namePatternMode = NamePatternMode.GLOB,
            sizeFilter = null,
            creationDateFilter = null,
            modificationDateFilter = null,
        ))

        assertEquals(setOf("top.txt", "deep.txt"), results.map { it.name }.toSet())
        assertTrue(results.all { Files.isRegularFile(it.path) })
    }

    @Test
    fun `owner is not read when ownerPattern is null`() {
        val dir = createTempDir()
        Files.write(dir.resolve("a.txt"), ByteArray(10))
        Files.write(dir.resolve("b.txt"), ByteArray(20))

        val criteria = FileSearchCriteria(
            rootPath = dir,
            namePattern = null,
            namePatternMode = NamePatternMode.GLOB,
            sizeFilter = null,
            creationDateFilter = null,
            modificationDateFilter = null,
        )

        var ownerCalls = 0
        var groupCalls = 0
        val service = FileSearchService(
            criteria,
            isWindows = false,
            ownerReader = { ownerCalls++; "u" },
            groupReader = { groupCalls++; "g" },
        )
        val results = mutableListOf<FileEntry>()
        service.search(
            onResult = { results.add(it) },
            isCancelled = { false },
            onProgress = { _, _ -> },
        )

        assertEquals(2, results.size)
        assertEquals(0, ownerCalls)
        assertEquals(0, groupCalls)
    }

    @Test
    fun `owner is read when ownerPattern is set`() {
        val dir = createTempDir()
        Files.write(dir.resolve("a.txt"), ByteArray(10))

        val criteria = FileSearchCriteria(
            rootPath = dir,
            namePattern = null,
            namePatternMode = NamePatternMode.GLOB,
            sizeFilter = null,
            creationDateFilter = null,
            modificationDateFilter = null,
            ownerPattern = "u",
        )

        var ownerCalls = 0
        val service = FileSearchService(
            criteria,
            isWindows = true,
            ownerReader = { ownerCalls++; "user" },
            groupReader = { "" },
        )
        service.search(
            onResult = { },
            isCancelled = { false },
            onProgress = { _, _ -> },
        )

        assertEquals(1, ownerCalls)
    }

    // --- Size filter ---

    @Test
    fun `size filter MORE_THAN`() {
        val dir = createTempDir()
        Files.write(dir.resolve("small.txt"), ByteArray(10))
        Files.write(dir.resolve("big.txt"), ByteArray(1000))

        val criteria = FileSearchCriteria(
            rootPath = dir,
            namePattern = null,
            namePatternMode = NamePatternMode.GLOB,
            sizeFilter = SizeFilter(SizeFilterMode.MORE_THAN, 500, null),
            creationDateFilter = null,
            modificationDateFilter = null,
        )

        val results = search(criteria)
        assertEquals(1, results.size)
        assertEquals("big.txt", results[0].name)
    }

    @Test
    fun `size filter LESS_THAN`() {
        val dir = createTempDir()
        Files.write(dir.resolve("small.txt"), ByteArray(10))
        Files.write(dir.resolve("big.txt"), ByteArray(1000))

        val criteria = FileSearchCriteria(
            rootPath = dir,
            namePattern = null,
            namePatternMode = NamePatternMode.GLOB,
            sizeFilter = SizeFilter(SizeFilterMode.LESS_THAN, 500, null),
            creationDateFilter = null,
            modificationDateFilter = null,
        )

        val results = search(criteria)
        assertEquals(1, results.size)
        assertEquals("small.txt", results[0].name)
    }

    @Test
    fun `size filter APPROX_EQUAL`() {
        val dir = createTempDir()
        Files.write(dir.resolve("close.txt"), ByteArray(105))
        Files.write(dir.resolve("far.txt"), ByteArray(500))

        val criteria = FileSearchCriteria(
            rootPath = dir,
            namePattern = null,
            namePatternMode = NamePatternMode.GLOB,
            sizeFilter = SizeFilter(SizeFilterMode.APPROX_EQUAL, 100, null),
            creationDateFilter = null,
            modificationDateFilter = null,
        )

        val results = search(criteria)
        assertEquals(1, results.size)
        assertEquals("close.txt", results[0].name)
    }

    @Test
    fun `size filter IN_BETWEEN`() {
        val dir = createTempDir()
        Files.write(dir.resolve("small.txt"), ByteArray(10))
        Files.write(dir.resolve("mid.txt"), ByteArray(500))
        Files.write(dir.resolve("big.txt"), ByteArray(2000))

        val criteria = FileSearchCriteria(
            rootPath = dir,
            namePattern = null,
            namePatternMode = NamePatternMode.GLOB,
            sizeFilter = SizeFilter(SizeFilterMode.IN_BETWEEN, 100, 1000),
            creationDateFilter = null,
            modificationDateFilter = null,
        )

        val results = search(criteria)
        assertEquals(1, results.size)
        assertEquals("mid.txt", results[0].name)
    }

    @Test
    fun `size filter skips directories`() {
        val dir = createTempDir()
        Files.createDirectory(dir.resolve("subdir"))
        Files.write(dir.resolve("file.txt"), ByteArray(100))

        val criteria = FileSearchCriteria(
            rootPath = dir,
            namePattern = null,
            namePatternMode = NamePatternMode.GLOB,
            sizeFilter = SizeFilter(SizeFilterMode.MORE_THAN, 0, null),
            creationDateFilter = null,
            modificationDateFilter = null,
        )

        val results = search(criteria)
        assertEquals(1, results.size)
        assertEquals("file.txt", results[0].name)
    }

    // --- Name pattern ---

    @Test
    fun `glob pattern matches`() {
        val dir = createTempDir()
        Files.write(dir.resolve("report.txt"), ByteArray(0))
        Files.write(dir.resolve("image.png"), ByteArray(0))

        val criteria = FileSearchCriteria(
            rootPath = dir,
            namePattern = "*.txt",
            namePatternMode = NamePatternMode.GLOB,
            sizeFilter = null,
            creationDateFilter = null,
            modificationDateFilter = null,
        )

        val results = search(criteria)
        assertEquals(1, results.size)
        assertEquals("report.txt", results[0].name)
    }

    @Test
    fun `regexp pattern matches`() {
        val dir = createTempDir()
        Files.write(dir.resolve("data_2024.csv"), ByteArray(0))
        Files.write(dir.resolve("notes.txt"), ByteArray(0))

        val criteria = FileSearchCriteria(
            rootPath = dir,
            namePattern = "\\d{4}",
            namePatternMode = NamePatternMode.REGEXP,
            sizeFilter = null,
            creationDateFilter = null,
            modificationDateFilter = null,
        )

        val results = search(criteria)
        assertEquals(1, results.size)
        assertEquals("data_2024.csv", results[0].name)
    }

    @Test
    fun `glob pattern is case-insensitive by default`() {
        val dir = createTempDir()
        Files.write(dir.resolve("Report.TXT"), ByteArray(0))
        Files.write(dir.resolve("image.png"), ByteArray(0))

        val criteria = FileSearchCriteria(
            rootPath = dir,
            namePattern = "*.txt",
            namePatternMode = NamePatternMode.GLOB,
            sizeFilter = null,
            creationDateFilter = null,
            modificationDateFilter = null,
        )

        val results = search(criteria)
        assertEquals(1, results.size)
        assertEquals("Report.TXT", results[0].name)
    }

    @Test
    fun `glob pattern case-sensitive when enabled`() {
        val dir = createTempDir()
        Files.write(dir.resolve("report.txt"), ByteArray(0))
        Files.write(dir.resolve("image.PNG"), ByteArray(0))

        val criteria = FileSearchCriteria(
            rootPath = dir,
            namePattern = "*.txt",
            namePatternMode = NamePatternMode.GLOB,
            caseSensitive = true,
            sizeFilter = null,
            creationDateFilter = null,
            modificationDateFilter = null,
        )

        val results = search(criteria)
        assertEquals(1, results.size)
        assertEquals("report.txt", results[0].name)
    }

    @Test
    fun `case-sensitive glob does not match a differently cased name`() {
        val dir = createTempDir()
        Files.write(dir.resolve("README.md"), ByteArray(0))
        Files.write(dir.resolve("readme.txt"), ByteArray(0))

        val criteria = FileSearchCriteria(
            rootPath = dir,
            namePattern = "readme*",
            namePatternMode = NamePatternMode.GLOB,
            caseSensitive = true,
            sizeFilter = null,
            creationDateFilter = null,
            modificationDateFilter = null,
        )

        val results = search(criteria)
        assertEquals(listOf("readme.txt"), results.map { it.name })
    }

    @Test
    fun `glob name matcher accepts names that are not valid local paths`() {
        val criteria = FileSearchCriteria(
            rootPath = Path.of("."),
            namePattern = "*.txt",
            namePatternMode = NamePatternMode.GLOB,
            sizeFilter = null,
            creationDateFilter = null,
            modificationDateFilter = null,
        )

        val matcher = compileNameMatcher(criteria)!!

        assertTrue(matcher("a:b.txt"))
        assertTrue(matcher("what?.TXT"))
        assertFalse(matcher("a:b.md"))
    }

    @Test
    fun `regexp pattern is case-insensitive by default`() {
        val dir = createTempDir()
        Files.write(dir.resolve("Data_2024.csv"), ByteArray(0))
        Files.write(dir.resolve("notes.txt"), ByteArray(0))

        val criteria = FileSearchCriteria(
            rootPath = dir,
            namePattern = "data",
            namePatternMode = NamePatternMode.REGEXP,
            sizeFilter = null,
            creationDateFilter = null,
            modificationDateFilter = null,
        )

        val results = search(criteria)
        assertEquals(1, results.size)
        assertEquals("Data_2024.csv", results[0].name)
    }

    @Test
    fun `regexp pattern case-sensitive when enabled`() {
        val dir = createTempDir()
        Files.write(dir.resolve("data_2024.csv"), ByteArray(0))
        Files.write(dir.resolve("notes.txt"), ByteArray(0))

        val criteria = FileSearchCriteria(
            rootPath = dir,
            namePattern = "^data",
            namePatternMode = NamePatternMode.REGEXP,
            caseSensitive = true,
            sizeFilter = null,
            creationDateFilter = null,
            modificationDateFilter = null,
        )

        val results = search(criteria)
        assertEquals(1, results.size)
        assertEquals("data_2024.csv", results[0].name)
    }

    @Test
    fun `simple glob without dot or star is wrapped`() {
        val dir = createTempDir()
        Files.write(dir.resolve("report.txt"), ByteArray(0))
        Files.write(dir.resolve("my_report.csv"), ByteArray(0))
        Files.write(dir.resolve("image.png"), ByteArray(0))

        val criteria = FileSearchCriteria(
            rootPath = dir,
            namePattern = "report",
            namePatternMode = NamePatternMode.GLOB,
            sizeFilter = null,
            creationDateFilter = null,
            modificationDateFilter = null,
        )

        val results = search(criteria)
        assertEquals(2, results.size)
        assertTrue(results.all { "report" in it.name.lowercase() })
    }

    @Test
    fun `glob with star is not wrapped`() {
        val dir = createTempDir()
        Files.write(dir.resolve("report.txt"), ByteArray(0))
        Files.write(dir.resolve("my_report.csv"), ByteArray(0))

        val criteria = FileSearchCriteria(
            rootPath = dir,
            namePattern = "report*",
            namePatternMode = NamePatternMode.GLOB,
            sizeFilter = null,
            creationDateFilter = null,
            modificationDateFilter = null,
        )

        val results = search(criteria)
        assertEquals(1, results.size)
        assertEquals("report.txt", results[0].name)
    }

    @Test
    fun `glob with dot is not wrapped`() {
        val dir = createTempDir()
        Files.write(dir.resolve("report.txt"), ByteArray(0))
        Files.write(dir.resolve("report.csv"), ByteArray(0))

        val criteria = FileSearchCriteria(
            rootPath = dir,
            namePattern = "report.txt",
            namePatternMode = NamePatternMode.GLOB,
            sizeFilter = null,
            creationDateFilter = null,
            modificationDateFilter = null,
        )

        val results = search(criteria)
        assertEquals(1, results.size)
        assertEquals("report.txt", results[0].name)
    }

    @Test(expected = FileSearchService.InvalidPatternException::class)
    fun `invalid glob pattern throws InvalidPatternException`() {
        val dir = createTempDir()
        Files.write(dir.resolve("file.txt"), ByteArray(0))

        val criteria = FileSearchCriteria(
            rootPath = dir,
            namePattern = "[invalid",
            namePatternMode = NamePatternMode.GLOB,
            sizeFilter = null,
            creationDateFilter = null,
            modificationDateFilter = null,
        )

        search(criteria)
    }

    @Test(expected = FileSearchService.InvalidPatternException::class)
    fun `invalid regex pattern throws InvalidPatternException`() {
        val dir = createTempDir()
        Files.write(dir.resolve("file.txt"), ByteArray(0))

        val criteria = FileSearchCriteria(
            rootPath = dir,
            namePattern = "(unclosed",
            namePatternMode = NamePatternMode.REGEXP,
            sizeFilter = null,
            creationDateFilter = null,
            modificationDateFilter = null,
        )

        search(criteria)
    }

    // --- Date filter ---

    @Test
    fun `modification date filter LATER`() {
        val dir = createTempDir()
        Files.write(dir.resolve("recent.txt"), ByteArray(0))

        val criteria = FileSearchCriteria(
            rootPath = dir,
            namePattern = null,
            namePatternMode = NamePatternMode.GLOB,
            sizeFilter = null,
            creationDateFilter = null,
            modificationDateFilter = DateFilter(
                mode = DateFilterMode.LATER,
                startMillis = 0,
                endMillis = 1000,
                startMillis2 = null,
                endMillis2 = null,
                text1 = "",
                text2 = null,
            ),
        )

        val results = search(criteria)
        assertEquals(1, results.size)
    }

    @Test
    fun `modification date filter EARLIER excludes recent files`() {
        val dir = createTempDir()
        Files.write(dir.resolve("recent.txt"), ByteArray(0))

        val criteria = FileSearchCriteria(
            rootPath = dir,
            namePattern = null,
            namePatternMode = NamePatternMode.GLOB,
            sizeFilter = null,
            creationDateFilter = null,
            modificationDateFilter = DateFilter(
                mode = DateFilterMode.EARLIER,
                startMillis = 1000,
                endMillis = 1000,
                startMillis2 = null,
                endMillis2 = null,
                text1 = "",
                text2 = null,
            ),
        )

        val results = search(criteria)
        assertTrue(results.isEmpty())
    }

    // --- Owner filter ---

    @Test
    fun `owner filter matches current user`() {
        val dir = createTempDir()
        val file = Files.write(dir.resolve("owned.txt"), ByteArray(0))

        // Get the actual owner of the file we just created
        val actualOwner = Files.getOwner(file).name

        val criteria = FileSearchCriteria(
            rootPath = dir,
            namePattern = null,
            namePatternMode = NamePatternMode.GLOB,
            sizeFilter = null,
            creationDateFilter = null,
            modificationDateFilter = null,
            ownerPattern = actualOwner,
        )

        val results = search(criteria)
        assertEquals(1, results.size)
        assertEquals("owned.txt", results[0].name)
    }

    @Test
    fun `owner filter partial match`() {
        val dir = createTempDir()
        val file = Files.write(dir.resolve("owned.txt"), ByteArray(0))

        val actualOwner = Files.getOwner(file).name
        // Use just the last few characters as a substring match
        val partial = actualOwner.takeLast((actualOwner.length / 2).coerceAtLeast(2))

        val criteria = FileSearchCriteria(
            rootPath = dir,
            namePattern = null,
            namePatternMode = NamePatternMode.GLOB,
            sizeFilter = null,
            creationDateFilter = null,
            modificationDateFilter = null,
            ownerPattern = partial,
        )

        val results = search(criteria)
        assertEquals(1, results.size)
    }

    @Test
    fun `owner filter case-insensitive`() {
        val dir = createTempDir()
        val file = Files.write(dir.resolve("owned.txt"), ByteArray(0))

        val actualOwner = Files.getOwner(file).name

        val criteria = FileSearchCriteria(
            rootPath = dir,
            namePattern = null,
            namePatternMode = NamePatternMode.GLOB,
            sizeFilter = null,
            creationDateFilter = null,
            modificationDateFilter = null,
            ownerPattern = actualOwner.uppercase(),
        )

        val results = search(criteria)
        assertEquals(1, results.size)
    }

    @Test
    fun `owner filter excludes non-matching`() {
        val dir = createTempDir()
        Files.write(dir.resolve("file.txt"), ByteArray(0))

        val criteria = FileSearchCriteria(
            rootPath = dir,
            namePattern = null,
            namePatternMode = NamePatternMode.GLOB,
            sizeFilter = null,
            creationDateFilter = null,
            modificationDateFilter = null,
            ownerPattern = "nonexistent_user_xyz_12345",
        )

        val results = search(criteria)
        assertTrue(results.isEmpty())
    }

    @Test
    fun `null owner pattern matches all files`() {
        val dir = createTempDir()
        Files.write(dir.resolve("a.txt"), ByteArray(0))
        Files.write(dir.resolve("b.txt"), ByteArray(0))

        val criteria = FileSearchCriteria(
            rootPath = dir,
            namePattern = null,
            namePatternMode = NamePatternMode.GLOB,
            sizeFilter = null,
            creationDateFilter = null,
            modificationDateFilter = null,
            ownerPattern = null,
        )

        val results = search(criteria)
        assertEquals(2, results.size)
    }

    // --- Group filter ---

    @Test
    fun `group filter excludes when no match`() {
        val dir = createTempDir()
        Files.write(dir.resolve("file.txt"), ByteArray(0))

        val criteria = FileSearchCriteria(
            rootPath = dir,
            namePattern = null,
            namePatternMode = NamePatternMode.GLOB,
            sizeFilter = null,
            creationDateFilter = null,
            modificationDateFilter = null,
            groupPattern = "nonexistent_group_xyz_12345",
        )

        // FileSearchService uses isWindows flag; on Windows group is "" so nothing matches
        // On Linux/macOS, group is set but won't match this fake name
        val results = search(criteria)
        assertTrue(results.isEmpty())
    }

    @Test
    fun `null group pattern matches all files`() {
        val dir = createTempDir()
        Files.write(dir.resolve("a.txt"), ByteArray(0))
        Files.write(dir.resolve("b.txt"), ByteArray(0))

        val criteria = FileSearchCriteria(
            rootPath = dir,
            namePattern = null,
            namePatternMode = NamePatternMode.GLOB,
            sizeFilter = null,
            creationDateFilter = null,
            modificationDateFilter = null,
            groupPattern = null,
        )

        val results = search(criteria)
        assertEquals(2, results.size)
    }

    // --- Combined owner + other filters ---

    @Test
    fun `owner filter combined with name pattern`() {
        val dir = createTempDir()
        val file = Files.write(dir.resolve("match.txt"), ByteArray(0))
        Files.write(dir.resolve("match.csv"), ByteArray(0))

        val actualOwner = Files.getOwner(file).name

        val criteria = FileSearchCriteria(
            rootPath = dir,
            namePattern = "*.txt",
            namePatternMode = NamePatternMode.GLOB,
            sizeFilter = null,
            creationDateFilter = null,
            modificationDateFilter = null,
            ownerPattern = actualOwner,
        )

        val results = search(criteria)
        assertEquals(1, results.size)
        assertEquals("match.txt", results[0].name)
    }

    @Test
    fun `owner filter combined with size filter`() {
        val dir = createTempDir()
        val file = Files.write(dir.resolve("big.txt"), ByteArray(1000))
        Files.write(dir.resolve("small.txt"), ByteArray(10))

        val actualOwner = Files.getOwner(file).name

        val criteria = FileSearchCriteria(
            rootPath = dir,
            namePattern = null,
            namePatternMode = NamePatternMode.GLOB,
            sizeFilter = SizeFilter(SizeFilterMode.MORE_THAN, 500, null),
            creationDateFilter = null,
            modificationDateFilter = null,
            ownerPattern = actualOwner,
        )

        val results = search(criteria)
        assertEquals(1, results.size)
        assertEquals("big.txt", results[0].name)
    }

    // --- Cancellation ---

    @Test
    fun `search respects cancellation`() {
        val dir = createTempDir()
        for (i in 1..100) {
            Files.write(dir.resolve("file$i.txt"), ByteArray(0))
        }

        val results = mutableListOf<FileEntry>()
        val service = FileSearchService(
            FileSearchCriteria(
                rootPath = dir,
                namePattern = null,
                namePatternMode = NamePatternMode.GLOB,
                sizeFilter = null,
                creationDateFilter = null,
                modificationDateFilter = null,
            ),
        )
        service.search(
            onResult = { results.add(it) },
            isCancelled = { results.size >= 5 },
            onProgress = { _, _ -> },
        )

        assertTrue(results.size < 100)
    }

    // --- Result kind (All/Files/Dirs) ---

    @Test
    fun `result kind ALL returns both files and directories`() {
        val dir = createTempDir()
        Files.createDirectory(dir.resolve("subdir"))
        Files.write(dir.resolve("file.txt"), ByteArray(10))

        val criteria = FileSearchCriteria(
            rootPath = dir,
            namePattern = null,
            namePatternMode = NamePatternMode.GLOB,
            resultKind = ResultKind.ALL,
            sizeFilter = null,
            creationDateFilter = null,
            modificationDateFilter = null,
        )

        val results = search(criteria)
        val names = results.map { it.name }.toSet()
        assertTrue("Should include file", "file.txt" in names)
        assertTrue("Should include directory", "subdir" in names)
    }

    @Test
    fun `result kind FILES excludes directories`() {
        val dir = createTempDir()
        Files.createDirectory(dir.resolve("subdir"))
        Files.write(dir.resolve("file.txt"), ByteArray(10))

        val criteria = FileSearchCriteria(
            rootPath = dir,
            namePattern = null,
            namePatternMode = NamePatternMode.GLOB,
            resultKind = ResultKind.FILES,
            sizeFilter = null,
            creationDateFilter = null,
            modificationDateFilter = null,
        )

        val results = search(criteria)
        assertEquals(1, results.size)
        assertEquals("file.txt", results[0].name)
        assertFalse(results[0].isDirectory)
    }

    @Test
    fun `result kind DIRS excludes files`() {
        val dir = createTempDir()
        Files.createDirectory(dir.resolve("subdir"))
        Files.write(dir.resolve("file.txt"), ByteArray(10))

        val criteria = FileSearchCriteria(
            rootPath = dir,
            namePattern = null,
            namePatternMode = NamePatternMode.GLOB,
            resultKind = ResultKind.DIRS,
            sizeFilter = null,
            creationDateFilter = null,
            modificationDateFilter = null,
        )

        val results = search(criteria)
        assertEquals(1, results.size)
        assertEquals("subdir", results[0].name)
        assertTrue(results[0].isDirectory)
    }

    @Test
    fun `result kind FILES combines with name pattern`() {
        val dir = createTempDir()
        Files.createDirectory(dir.resolve("report"))
        Files.write(dir.resolve("report.txt"), ByteArray(10))
        Files.write(dir.resolve("image.png"), ByteArray(10))

        val criteria = FileSearchCriteria(
            rootPath = dir,
            namePattern = "report*",
            namePatternMode = NamePatternMode.GLOB,
            resultKind = ResultKind.FILES,
            sizeFilter = null,
            creationDateFilter = null,
            modificationDateFilter = null,
        )

        val results = search(criteria)
        assertEquals(1, results.size)
        assertEquals("report.txt", results[0].name)
    }

    private fun linkSearch(dir: Path, kind: ResultKind): List<FileEntry> = search(
        FileSearchCriteria(
            rootPath = dir,
            namePattern = null,
            namePatternMode = NamePatternMode.GLOB,
            sizeFilter = null,
            creationDateFilter = null,
            modificationDateFilter = null,
            resultKind = kind,
            symlinkFilter = SymlinkSearchFilter.ONLY,
        ),
    )

    @Test
    fun `a link to a folder is found as a folder and a link to a file as a file`() {
        val dir = createTempDir()
        Files.writeString(Files.createDirectories(dir.resolve("real")).resolve("inside.txt"), "x")
        Files.writeString(dir.resolve("f.txt"), "x")
        val created = runCatching {
            Files.createSymbolicLink(dir.resolve("dir-link"), Path.of("real"))
            Files.createSymbolicLink(dir.resolve("file-link"), Path.of("f.txt"))
        }
        assumeTrue("symlinks not creatable here: ${created.exceptionOrNull()?.message}", created.isSuccess)

        val folders = linkSearch(dir, ResultKind.DIRS)
        val files = linkSearch(dir, ResultKind.FILES)

        assertEquals(listOf("dir-link"), folders.map { it.name })
        assertTrue(folders.single().isDirectory)
        assertEquals(listOf("file-link"), files.map { it.name })
        assertTrue(!files.single().isDirectory)
    }

    private fun contentCriteria(dir: Path, needle: String, caseSensitive: Boolean = true) = FileSearchCriteria(
        rootPath = dir,
        namePattern = null,
        namePatternMode = NamePatternMode.GLOB,
        contentPattern = needle,
        contentCaseSensitive = caseSensitive,
        sizeFilter = null,
        creationDateFilter = null,
        modificationDateFilter = null,
    )

    @Test
    fun `content search checks for cancel many times inside one very long line`() {
        val dir = createTempDir()
        Files.writeString(dir.resolve("long.txt"), "x".repeat(4 * 1024 * 1024) + "needle")
        val polls = java.util.concurrent.atomic.AtomicInteger()
        val results = mutableListOf<FileEntry>()

        FileSearchService(contentCriteria(dir, "needle")).search(
            onResult = { results.add(it) },
            isCancelled = { polls.incrementAndGet(); false },
            onProgress = { _, _ -> },
        )

        assertEquals(listOf("long.txt"), results.map { it.name })
        assertTrue("polled ${polls.get()} times", polls.get() > 20)
    }

    @Test
    fun `content search finds text that lies across its reading steps`() {
        val dir = createTempDir()
        for (shift in 0..6) {
            Files.writeString(dir.resolve("at$shift.txt"), "x".repeat(65536 - shift) + "NeEdLe" + "y".repeat(100))
        }
        Files.writeString(dir.resolve("none.txt"), "x".repeat(65536) + "needl" + "\n" + "e")

        val exact = search(contentCriteria(dir, "NeEdLe"))
        val anyCase = search(contentCriteria(dir, "needle", caseSensitive = false))

        assertEquals((0..6).map { "at$it.txt" }.toSet(), exact.map { it.name }.toSet())
        assertEquals((0..6).map { "at$it.txt" }.toSet(), anyCase.map { it.name }.toSet())
    }
}
