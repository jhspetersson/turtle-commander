package io.github.jhspetersson.turtlecommander.service

import kotlinx.coroutines.runBlocking
import org.apache.commons.compress.archivers.cpio.CpioArchiveEntry
import org.apache.commons.compress.archivers.cpio.CpioArchiveOutputStream
import org.apache.commons.compress.archivers.cpio.CpioConstants
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.archivers.tar.TarConstants
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

class ArchiveServiceExtractUnresolvedLinkTest {

    private lateinit var dir: Path
    private lateinit var destination: Path
    private val errors = mutableListOf<Pair<Path, Exception>>()
    private val progress = mutableListOf<String>()
    private var total = -1

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("extract-unresolved-link-")
        destination = Files.createDirectories(dir.resolve("out"))
    }

    @After
    fun tearDown() {
        dir.toFile().deleteRecursively()
    }

    private fun tar(): Path {
        val archive = dir.resolve("links.tar")
        TarArchiveOutputStream(Files.newOutputStream(archive)).use { out ->
            val file = TarArchiveEntry("etc/real.txt")
            file.size = 4
            out.putArchiveEntry(file)
            out.write("real".toByteArray())
            out.closeArchiveEntry()
            val link = TarArchiveEntry("etc/up", TarConstants.LF_SYMLINK)
            link.linkName = "../../outside"
            out.putArchiveEntry(link)
            out.closeArchiveEntry()
        }
        return archive
    }

    private fun cpio(): Path {
        val archive = dir.resolve("links.cpio")
        CpioArchiveOutputStream(Files.newOutputStream(archive)).use { out ->
            val body = "real".toByteArray()
            val file = CpioArchiveEntry("etc/real.txt")
            file.mode = (CpioConstants.C_ISREG or 0b110_100_100).toLong()
            file.size = body.size.toLong()
            out.putArchiveEntry(file)
            out.write(body)
            out.closeArchiveEntry()
            val target = "../../outside".toByteArray()
            val link = CpioArchiveEntry("etc/up")
            link.mode = (CpioConstants.C_ISLNK or 0b111_111_111).toLong()
            link.size = target.size.toLong()
            out.putArchiveEntry(link)
            out.write(target)
            out.closeArchiveEntry()
        }
        return archive
    }

    private fun payloadTar(name: String = "payload.tar", entryName: String = "etc/up/payload.txt"): Path {
        val archive = dir.resolve(name)
        TarArchiveOutputStream(Files.newOutputStream(archive)).use { out ->
            val body = "payload".toByteArray()
            val file = TarArchiveEntry(entryName)
            file.size = body.size.toLong()
            out.putArchiveEntry(file)
            out.write(body)
            out.closeArchiveEntry()
        }
        return archive
    }

    private fun extract(archive: Path) = runBlocking {
        ArchiveService().extractArchiveWithProgress(
            archivePath = archive,
            destination = destination,
            initialPolicy = OverwritePolicy.OVERWRITE_ALL,
            onProgress = { _, name -> progress.add(name.replace('\\', '/')) },
            onOverwriteConfirm = { OverwriteResponse.OVERWRITE_ALL },
            onError = { path, e -> errors.add(path to e) },
            isCancelled = { false },
            onTotal = { total = it },
        )
    }

    private fun assertEscapingLinkRefused() {
        val link = destination.resolve("etc").resolve("up")
        assertEquals("real", Files.readString(destination.resolve("etc").resolve("real.txt")))
        assertFalse(Files.exists(link, LinkOption.NOFOLLOW_LINKS))
        assertEquals(listOf(link), errors.map { it.first })
        assertTrue(errors.single().second.message, errors.single().second.message!!.contains("escapes the extraction destination"))
        assertTrue(progress.toString(), "etc/up" in progress)
        assertEquals(progress.size, total)
    }

    @Test
    fun `a tar link escaping the destination is refused`() {
        extract(tar())

        assertEscapingLinkRefused()
    }

    @Test
    fun `a cpio link escaping the destination is refused`() {
        extract(cpio())

        assertEscapingLinkRefused()
    }

    @Test
    fun `a later archive cannot write through an escaping link`() {
        extract(tar())
        extract(payloadTar())

        assertFalse(Files.exists(dir.resolve("outside").resolve("payload.txt")))
        assertEquals("payload", Files.readString(destination.resolve("etc/up/payload.txt")))
    }

    @Test
    fun `a pre-existing symlink ancestor is refused`() {
        val outside = Files.createDirectories(dir.resolve("outside"))
        val link = destination.resolve("pivot")
        val created = runCatching { Files.createSymbolicLink(link, outside) }
        assumeTrue("symlinks not creatable here: ${created.exceptionOrNull()?.message}", created.isSuccess)

        extract(payloadTar(entryName = "pivot/payload.txt"))

        assertFalse(Files.exists(outside.resolve("payload.txt")))
        assertTrue(Files.isSymbolicLink(link))
        assertEquals(listOf(link, link.resolve("payload.txt")), errors.map { it.first })
    }

    @Test
    fun `an existing file is replaced by the link only when overwriting`() {
        val existing = Files.createDirectories(destination.resolve("etc")).resolve("up")
        Files.writeString(existing, "mine")

        runBlocking {
            ArchiveService().extractArchiveWithProgress(
                archivePath = tar(),
                destination = destination,
                initialPolicy = OverwritePolicy.SKIP_ALL,
                onProgress = { _, _ -> },
                onOverwriteConfirm = { OverwriteResponse.SKIP_ALL },
                onError = { path, e -> errors.add(path to e) },
                isCancelled = { false },
            )
        }

        assertEquals("mine", Files.readString(existing))
        assertEquals(emptyList<Pair<Path, Exception>>(), errors)
    }

    @Test
    fun `cancel at an overwrite question also stops the links`() {
        Files.writeString(Files.createDirectories(destination.resolve("etc")).resolve("real.txt"), "mine")

        runBlocking {
            ArchiveService().extractArchiveWithProgress(
                archivePath = tar(),
                destination = destination,
                initialPolicy = OverwritePolicy.ASK,
                onProgress = { _, _ -> },
                onOverwriteConfirm = { OverwriteResponse.CANCEL },
                onError = { path, e -> errors.add(path to e) },
                isCancelled = { false },
            )
        }

        assertEquals("mine", Files.readString(destination.resolve("etc").resolve("real.txt")))
        assertTrue(!Files.exists(destination.resolve("etc").resolve("up"), LinkOption.NOFOLLOW_LINKS))
        assertEquals(emptyList<Pair<Path, Exception>>(), errors)
    }

    @Test
    fun `overwrite if older leaves an existing file where a link would go`() {
        val existing = Files.createDirectories(destination.resolve("etc")).resolve("up")
        Files.writeString(existing, "mine")

        runBlocking {
            ArchiveService().extractArchiveWithProgress(
                archivePath = tar(),
                destination = destination,
                initialPolicy = OverwritePolicy.IF_OLDER,
                onProgress = { _, _ -> },
                onOverwriteConfirm = { OverwriteResponse.OVERWRITE_ALL_IF_OLDER },
                onError = { path, e -> errors.add(path to e) },
                isCancelled = { false },
            )
        }

        assertTrue(Files.isRegularFile(existing, LinkOption.NOFOLLOW_LINKS))
        assertEquals("mine", Files.readString(existing))
        assertEquals(emptyList<Pair<Path, Exception>>(), errors)
    }
}
