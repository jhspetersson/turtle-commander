package io.github.jhspetersson.turtlecommander.operation

import io.github.jhspetersson.turtlecommander.util.deleteIfExistsClearingReadOnly
import io.github.jhspetersson.turtlecommander.util.stagingSibling
import io.github.jhspetersson.turtlecommander.util.stagingToken
import io.github.jhspetersson.turtlecommander.util.withReadOnlyCleared
import io.github.jhspetersson.turtlecommander.vfs.OpenVfsRegistry
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.zip.CRC32

object SplitFileOperation {

    fun split(
        sourceFile: Path,
        targetDirectory: Path,
        chunkSize: Long,
        onProgress: (chunkIndex: Int, totalChunks: Int, bytesWritten: Long, totalBytes: Long) -> Unit,
        isCancelled: () -> Boolean,
        parts: Int = 0,
    ): Int {
        require(parts > 0 || chunkSize > 0) { "Chunk size must be positive, got $chunkSize" }
        val fileSize = Files.size(sourceFile)
        require(parts <= 0 || fileSize == 0L || parts <= fileSize) {
            "Cannot split $fileSize byte(s) into $parts parts"
        }
        val fileName = sourceFile.fileName.toString()
        val chunkCount = when {
            parts <= 0 -> chunkCount(fileSize, chunkSize)
            fileSize == 0L -> 1L
            else -> parts.toLong()
        }
        val sizeOfChunk: (Int) -> Long = { index ->
            if (parts <= 0) chunkSize else fileSize / parts + if (index <= fileSize % parts) 1 else 0
        }
        require(chunkCount <= MAX_CHUNKS) { "Chunk size is too small: $chunkCount parts, the limit is $MAX_CHUNKS" }
        val totalChunks = chunkCount.toInt()
        val extensionWidth = extensionWidth(totalChunks)

        Files.createDirectories(targetDirectory)

        val crc32 = CRC32()
        var totalBytesRead = 0L
        var chunkIndex = 0
        val pendingChunks = mutableListOf<Pair<Path, Path>>()
        var cancelled = false
        val token = stagingToken()

        try {
            OpenVfsRegistry.materializeIfNeeded(sourceFile)
            BufferedInputStream(Files.newInputStream(sourceFile), BUFFER_SIZE).use { input ->
                if (fileSize == 0L) {
                    // Create a single empty chunk file for zero-byte files
                    val chunkPath = chunkPath(targetDirectory, fileName, 1, extensionWidth)
                    val tempPath = tempPath(chunkPath, token)
                    Files.createFile(tempPath)
                    pendingChunks.add(tempPath to chunkPath)
                    onProgress(1, 1, 0L, 0L)
                }
                while (totalBytesRead < fileSize) {
                    if (isCancelled()) { cancelled = true; break }

                    chunkIndex++
                    val chunkPath = chunkPath(targetDirectory, fileName, chunkIndex, extensionWidth)
                    val tempPath = tempPath(chunkPath, token)
                    var chunkBytesWritten = 0L
                    val chunkLimit = sizeOfChunk(chunkIndex)
                    val chunkOutput = Files.newOutputStream(tempPath, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
                    pendingChunks.add(tempPath to chunkPath)

                    BufferedOutputStream(chunkOutput, BUFFER_SIZE).use { output ->
                        val buffer = ByteArray(BUFFER_SIZE)
                        while (chunkBytesWritten < chunkLimit && totalBytesRead < fileSize) {
                            if (isCancelled()) { cancelled = true; return@use }

                            val toRead = minOf(BUFFER_SIZE.toLong(), chunkLimit - chunkBytesWritten, fileSize - totalBytesRead).toInt()
                            val bytesRead = input.read(buffer, 0, toRead)
                            if (bytesRead == -1) {
                                throw IOException(
                                    "Source file shrank during split: expected $fileSize bytes but only $totalBytesRead were readable",
                                )
                            }

                            output.write(buffer, 0, bytesRead)
                            crc32.update(buffer, 0, bytesRead)
                            chunkBytesWritten += bytesRead
                            totalBytesRead += bytesRead

                            onProgress(chunkIndex, totalChunks, totalBytesRead, fileSize)
                        }
                    }
                }
            }

            if (cancelled || isCancelled()) {
                deleteTempFiles(pendingChunks)
                return 0
            }
        } catch (e: Exception) {
            deleteTempFiles(pendingChunks)
            throw e
        }

        publish(targetDirectory, fileName, pendingChunks, fileSize, crc32.value, token)
        return pendingChunks.size
    }

    private fun publish(
        targetDirectory: Path,
        fileName: String,
        pendingChunks: List<Pair<Path, Path>>,
        fileSize: Long,
        crc32Value: Long,
        token: String,
    ) {
        val setAside = mutableListOf<Pair<Path, Path>>()
        val published = mutableListOf<Path>()
        try {
            for (old in existingChunkFiles(targetDirectory, fileName)) {
                if (!Files.isRegularFile(old, LinkOption.NOFOLLOW_LINKS)) continue
                val aside = stagingPath(old, token, OLD_SUFFIX)
                Files.move(old, aside)
                setAside.add(old to aside)
            }
            for ((tempPath, chunkPath) in pendingChunks) {
                Files.move(tempPath, chunkPath)
                published.add(chunkPath)
            }
            published.add(targetDirectory.resolve("$fileName.crc"))
            writeCrcFile(targetDirectory, fileName, fileSize, crc32Value, pendingChunks.size)
        } catch (e: Exception) {
            for (path in published) {
                try {
                    deleteIfExistsClearingReadOnly(path)
                } catch (cleanup: Exception) {
                    e.addSuppressed(cleanup)
                }
            }
            for ((old, aside) in setAside.asReversed()) {
                try {
                    Files.move(aside, old)
                } catch (restore: Exception) {
                    e.addSuppressed(restore)
                }
            }
            deleteTempFiles(pendingChunks)
            throw e
        }
        for ((_, aside) in setAside) {
            try {
                deleteIfExistsClearingReadOnly(aside)
            } catch (_: Exception) {
            }
        }
    }

    fun chunkCount(fileSize: Long, chunkSize: Long): Long =
        if (fileSize <= 0L) 1L else (fileSize - 1) / chunkSize + 1

    fun existingChunkFiles(targetDirectory: Path, fileName: String): List<Path> {
        if (!Files.isDirectory(targetDirectory)) return emptyList()
        val found = LinkedHashSet<Path>()
        val crcPath = targetDirectory.resolve("$fileName.crc")
        if (Files.isRegularFile(crcPath)) found.add(crcPath)
        found.addAll(recordedChunkFiles(targetDirectory, fileName, crcPath))
        found.addAll(CombineFilesOperation.findChunkFiles(targetDirectory, fileName))
        return found.toList()
    }

    fun readRecordedParts(crcPath: Path): Int? {
        if (!Files.isRegularFile(crcPath)) return null
        val lines = runCatching { CombineFilesOperation.readCrcLines(crcPath) }.getOrNull() ?: return null
        val value = lines.firstOrNull { it.startsWith("parts=") }?.substringAfter('=')?.trim() ?: return null
        return value.toIntOrNull()?.takeIf { it > 0 }
    }

    private fun recordedChunkFiles(targetDirectory: Path, fileName: String, crcPath: Path): List<Path> {
        val parts = readRecordedParts(crcPath) ?: return emptyList()
        val width = extensionWidth(parts)
        return (1..parts)
            .map { chunkPath(targetDirectory, fileName, it, width) }
            .filter { Files.isRegularFile(it) }
    }

    private fun chunkPath(targetDirectory: Path, fileName: String, index: Int, extensionWidth: Int): Path {
        val ext = index.toString().padStart(extensionWidth, '0')
        return targetDirectory.resolve("$fileName.$ext")
    }

    private fun tempPath(chunkPath: Path, token: String): Path = stagingPath(chunkPath, token, TEMP_SUFFIX)

    private fun stagingPath(path: Path, token: String, suffix: String): Path =
        stagingSibling(path, "split", token, "." + path.fileName.toString().substringAfterLast('.') + suffix)

    private fun deleteTempFiles(pendingChunks: List<Pair<Path, Path>>) {
        for ((tempPath, _) in pendingChunks) {
            try {
                Files.deleteIfExists(tempPath)
            } catch (_: Exception) {
            }
        }
    }

    private fun writeCrcFile(targetDirectory: Path, fileName: String, fileSize: Long, crc32Value: Long, parts: Int) {
        val crcHex = String.format("%08X", crc32Value)
        val crcContent = "filename=$fileName\nsize=$fileSize\ncrc32=$crcHex\nparts=$parts\n"
        val crcPath = targetDirectory.resolve("$fileName.crc")
        withReadOnlyCleared(crcPath) { Files.writeString(crcPath, crcContent) }
    }

    private fun extensionWidth(totalChunks: Int): Int {
        return when {
            totalChunks <= 999 -> 3
            totalChunks <= 9999 -> 4
            totalChunks <= 99999 -> 5
            else -> 6
        }
    }

    const val MAX_CHUNKS = 999_999
    private const val BUFFER_SIZE = 64 * 1024
    private const val TEMP_SUFFIX = ".part"
    private const val OLD_SUFFIX = ".tc-old"
}
