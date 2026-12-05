package io.github.jhspetersson.turtlecommander.vfs

import com.intellij.openapi.diagnostic.thisLogger
import org.apache.commons.compress.archivers.ar.ArArchiveEntry
import org.apache.commons.compress.archivers.ar.ArArchiveInputStream
import org.apache.commons.compress.archivers.ar.ArArchiveOutputStream
import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime

class ArFileSystemProvider : VirtualFileSystemProvider {
    companion object {
        val ARCHIVE_EXTENSIONS = setOf("ar", "a", "deb")
    }

    override fun supportsExtension(ext: String): Boolean {
        return ext in ARCHIVE_EXTENSIONS
    }

    override fun create(archivePath: Path): VirtualFileSystem = create(archivePath, null)

    override fun create(archivePath: Path, openProgress: VfsOpenProgress?): VirtualFileSystem {
        return ArVirtualFileSystem(archivePath, openProgress)
    }
}

class ArVirtualFileSystem(
    override val archivePath: Path,
    openProgress: VfsOpenProgress? = null,
    private val repackOutput: (Path) -> OutputStream = { Files.newOutputStream(it) },
) : AbstractTempDirVirtualFileSystem("turtle-ar-", openProgress) {

    override val storesEmptyDirectories: Boolean get() = false

    private data class ArEntryMetadata(
        val mode: Int,
        val userId: Int,
        val groupId: Int,
        val lastModifiedSeconds: Long,
        val extractedModifiedSeconds: Long,
        val extractedSize: Long,
        val ordinal: Int,
        val headerOffset: Long,
    )

    private class ArSymbol(val name: ByteArray, val memberOffset: Long)

    private class ArMember(
        val path: Path,
        val name: String,
        val attrs: BasicFileAttributes,
        val metadata: ArEntryMetadata?,
    ) {
        val modifiedSeconds: Long get() = attrs.lastModifiedTime().toMillis() / 1000

        val unchanged: Boolean
            get() = metadata != null && metadata.extractedModifiedSeconds == modifiedSeconds && metadata.extractedSize == attrs.size()

        val storedLength: Long get() = storedLengthOf(name, attrs.size())
    }

    private class BsdSymbolTable(
        val memberName: String,
        val wide: Boolean,
        val order: ByteOrder,
        val entries: List<LongArray>,
        val strings: ByteArray,
    )

    private var bsdSymbols: BsdSymbolTable? = null

    private var symbols: List<ArSymbol>? = null

    private var wideSymbols = false

    /**
     * Metadata captured at extract time keyed by the original AR entry name. Repack uses this
     * to preserve mode/uid/gid/mtime rather than resetting every entry to 0644/root/root.
     * Entries that were created after extraction (not present here) fall back to sensible defaults.
     */
    private val entryMetadata = mutableMapOf<String, ArEntryMetadata>()

    init {
        openTempDir()
    }

    override fun extract(into: Path) {
        val progress = takeOpenProgress()
        entryMetadata.clear()
        symbols = null
        wideSymbols = false
        bsdSymbols = null
        var startsWithSymbolTable = false
        val headerOffsets = memberHeaderOffsets()
        Files.newInputStream(archivePath).use { raw ->
            ArArchiveInputStream(raw).use { ar ->
                var ordinal = -1
                var entry = ar.nextEntry
                while (entry != null) {
                    ordinal++
                    if (progress.isCancelled) break
                    val name = entry.name.trimEnd(NAME_PADDING)
                    progress.onEntry(0, 0, name)
                    if (ordinal == 0 && name in BSD_SYMBOL_TABLES) {
                        bsdSymbols = parseBsdSymbolTable(name, ar.readBytes())
                        entry = ar.nextEntry
                        continue
                    }
                    val wide = entry.name.trimEnd('/') == WIDE_SYMBOL_TABLE
                    if (ordinal == 0 && (entry.name.isEmpty() || wide)) {
                        wideSymbols = wide
                        startsWithSymbolTable = true
                        symbols = parseSymbolTable(ar.readBytes(), wide)
                        entry = ar.nextEntry
                        continue
                    }
                    if (ordinal == 1 && startsWithSymbolTable && entry.name.isEmpty()) {
                        reportUnextractable(
                            MICROSOFT_LINKER_MEMBER,
                            IOException("a Microsoft library index cannot be rewritten"),
                        )
                        entry = ar.nextEntry
                        continue
                    }
                    val entryPath = resolveEntryPath(into, name)
                    if (entryPath == null) {
                        entry = ar.nextEntry
                        continue
                    }
                    if (Files.exists(entryPath)) {
                        reportUnextractable(name, IOException("duplicate member name"))
                        entry = ar.nextEntry
                        continue
                    }
                    Files.createDirectories(entryPath.parent)
                    Files.copy(ar, entryPath)
                    try {
                        if (entry.lastModifiedDate != null) {
                            Files.setLastModifiedTime(entryPath, FileTime.fromMillis(entry.lastModifiedDate.time))
                        }
                    } catch (e: Exception) {
                        thisLogger().debug("Failed to set modified time for ar entry: $name", e)
                    }
                    entryMetadata[name] = ArEntryMetadata(
                        mode = entry.mode,
                        userId = entry.userId,
                        groupId = entry.groupId,
                        lastModifiedSeconds = entry.lastModified,
                        extractedModifiedSeconds = Files.getLastModifiedTime(entryPath).toMillis() / 1000,
                        extractedSize = Files.size(entryPath),
                        ordinal = ordinal,
                        headerOffset = headerOffsets.getOrElse(ordinal) { -1L },
                    )
                    entry = ar.nextEntry
                }
            }
        }
    }

    override fun onRenamed(source: Path, target: Path) {
        // Carry metadata over to the new name so repack keeps the original mode/uid/gid/mtime.
        val oldName = tempDir.relativize(source).toString().replace('\\', '/')
        val newRelativeName = tempDir.relativize(target).toString().replace('\\', '/')
        entryMetadata.remove(oldName)?.let { entryMetadata[newRelativeName] = it }
    }

    override fun repack(from: Path) {
        repackAtomically(archivePath) { target ->
            CompressedStreams.bufferedOutput(repackOutput(target)).use { raw ->
                ArArchiveOutputStream(raw).use { ar ->
                    ar.setLongFileMode(ArArchiveOutputStream.LONGFILE_BSD)
                    val members = mutableListOf<ArMember>()
                    forEachArchiveEntry(from) { path, relativeName ->
                        val attrs = Files.readAttributes(path, BasicFileAttributes::class.java)
                        if (!attrs.isDirectory) members += ArMember(path, relativeName, attrs, entryMetadata[relativeName])
                    }
                    members.sortWith(compareBy({ it.metadata?.ordinal ?: Int.MAX_VALUE }, { it.name }))
                    val bsdTable = bsdSymbolTableFor(members)
                    if (bsdTable != null) {
                        val tableName = bsdSymbols!!.memberName
                        ar.putArchiveEntry(ArArchiveEntry(tableName, bsdTable.size.toLong(), 0, 0, 0, System.currentTimeMillis() / 1000))
                        ar.write(bsdTable)
                        ar.closeArchiveEntry()
                    }
                    symbolTableFor(members)?.let { table ->
                        val tableName = if (wideSymbols) "$WIDE_SYMBOL_TABLE/" else "/"
                        ar.putArchiveEntry(ArArchiveEntry(tableName, table.size.toLong(), 0, 0, 0, System.currentTimeMillis() / 1000))
                        ar.write(table)
                        ar.closeArchiveEntry()
                    }
                    for (member in members) {
                        try {
                            val metadata = member.metadata
                            val entry = ArArchiveEntry(
                                member.name,
                                member.attrs.size(),
                                metadata?.userId ?: 0,
                                metadata?.groupId ?: 0,
                                metadata?.mode ?: DEFAULT_FILE_MODE,
                                metadata?.takeIf { it.extractedModifiedSeconds == member.modifiedSeconds }?.lastModifiedSeconds
                                    ?: member.modifiedSeconds,
                            )
                            ar.putArchiveEntry(entry)
                            Files.copy(member.path, ar)
                            ar.closeArchiveEntry()
                        } catch (e: Exception) {
                            throw IOException("Failed to repack entry '${member.name}': ${e.message ?: e.javaClass.simpleName}", e)
                        }
                    }
                }
            }
        }
    }

    private fun memberHeaderOffsets(): List<Long> = runCatching {
        val offsets = mutableListOf<Long>()
        FileChannel.open(archivePath, StandardOpenOption.READ).use { channel ->
            val header = ByteBuffer.allocate(HEADER_LENGTH)
            var position = MAGIC_LENGTH
            while (position + HEADER_LENGTH <= channel.size()) {
                header.clear()
                while (header.hasRemaining() && channel.read(header, position + header.position()) > 0) Unit
                if (header.hasRemaining()) break
                val text = String(header.array(), Charsets.US_ASCII)
                val size = text.substring(SIZE_FIELD_OFFSET, SIZE_FIELD_OFFSET + SIZE_FIELD_LENGTH).trim().toLong()
                if (text.substring(0, NAME_FIELD_LENGTH).trim() != GNU_NAME_TABLE) offsets += position
                position += HEADER_LENGTH + size
                position += position % 2
            }
        }
        offsets
    }.getOrDefault(emptyList())

    private fun parseSymbolTable(bytes: ByteArray, wide: Boolean): List<ArSymbol>? = runCatching {
        val buffer = ByteBuffer.wrap(bytes)
        val width = if (wide) Long.SIZE_BYTES else Int.SIZE_BYTES
        val declared = if (wide) buffer.long else buffer.int.toLong()
        if (declared < 0 || declared * width > buffer.remaining()) return null
        val count = declared.toInt()
        val offsets = LongArray(count) { if (wide) buffer.long else buffer.int.toLong() and 0xFFFFFFFFL }
        val result = ArrayList<ArSymbol>(count)
        var start = buffer.position()
        for (offset in offsets) {
            var end = start
            while (bytes[end] != 0.toByte()) end++
            result += ArSymbol(bytes.copyOfRange(start, end), offset)
            start = end + 1
        }
        result
    }.getOrNull()

    private fun parseBsdSymbolTable(memberName: String, bytes: ByteArray): BsdSymbolTable? {
        val wide = memberName.startsWith(BSD_WIDE_SYMBOL_TABLE)
        val width = if (wide) Long.SIZE_BYTES else Int.SIZE_BYTES
        for (order in listOf(ByteOrder.LITTLE_ENDIAN, ByteOrder.BIG_ENDIAN)) {
            val buffer = ByteBuffer.wrap(bytes).order(order)
            fun next(): Long = if (wide) buffer.long else buffer.int.toLong() and 0xFFFFFFFFL
            if (buffer.remaining() < width) continue
            val entriesLength = next()
            if (entriesLength < 0 || entriesLength % (2 * width) != 0L || entriesLength > buffer.remaining() - width) continue
            val entries = List((entriesLength / (2 * width)).toInt()) { longArrayOf(next(), next()) }
            val stringsLength = next()
            if (stringsLength < 0 || stringsLength > buffer.remaining()) continue
            val strings = bytes.copyOfRange(buffer.position(), buffer.position() + stringsLength.toInt())
            return BsdSymbolTable(memberName, wide, order, entries, strings)
        }
        return null
    }

    private fun bsdSymbolTableFor(members: List<ArMember>): ByteArray? {
        val recorded = bsdSymbols ?: return null
        if (members.any { !it.unchanged }) return null
        val present = members.mapNotNull { it.metadata?.headerOffset }.toSet()
        val kept = recorded.entries.filter { it[1] in present }
        val width = if (recorded.wide) Long.SIZE_BYTES else Int.SIZE_BYTES
        val tableSize = width + kept.size * 2 * width + width + recorded.strings.size
        var position = MAGIC_LENGTH + storedLengthOf(recorded.memberName, tableSize.toLong())
        val moved = HashMap<Long, Long>()
        for (member in members) {
            member.metadata?.let { moved[it.headerOffset] = position }
            position += member.storedLength
        }
        if (!recorded.wide && position > 0xFFFFFFFFL) return null
        val table = ByteBuffer.allocate(tableSize).order(recorded.order)
        fun put(value: Long) {
            if (recorded.wide) table.putLong(value) else table.putInt(value.toInt())
        }
        put(kept.size.toLong() * 2 * width)
        for (entry in kept) {
            put(entry[0])
            put(moved.getValue(entry[1]))
        }
        put(recorded.strings.size.toLong())
        table.put(recorded.strings)
        return table.array()
    }

    private fun symbolTableFor(members: List<ArMember>): ByteArray? {
        val recorded = symbols ?: return null
        if (members.any { !it.unchanged }) return null
        val present = members.mapNotNull { it.metadata?.headerOffset }.toSet()
        val kept = recorded.filter { it.memberOffset in present }
        val width = if (wideSymbols) Long.SIZE_BYTES else Int.SIZE_BYTES
        val tableSize = width + kept.size * width + kept.sumOf { it.name.size + 1 }
        var position = MAGIC_LENGTH + HEADER_LENGTH + tableSize + tableSize % 2
        val moved = HashMap<Long, Long>()
        for (member in members) {
            member.metadata?.let { moved[it.headerOffset] = position }
            position += member.storedLength
        }
        if (!wideSymbols && position > 0xFFFFFFFFL) return null
        val table = ByteBuffer.allocate(tableSize)
        if (wideSymbols) table.putLong(kept.size.toLong()) else table.putInt(kept.size)
        for (symbol in kept) {
            val offset = moved.getValue(symbol.memberOffset)
            if (wideSymbols) table.putLong(offset) else table.putInt(offset.toInt())
        }
        for (symbol in kept) {
            table.put(symbol.name)
            table.put(0)
        }
        return table.array()
    }

    companion object {
        // Default mode for newly added entries that have no recorded metadata: 0100644 (rw-r--r--).
        private const val DEFAULT_FILE_MODE = 0x81A4
        private const val MAGIC_LENGTH = 8L
        private const val HEADER_LENGTH = 60
        private const val NAME_FIELD_LENGTH = 16
        private const val SIZE_FIELD_OFFSET = 48
        private const val SIZE_FIELD_LENGTH = 10
        private const val GNU_NAME_TABLE = "//"
        private const val WIDE_SYMBOL_TABLE = "/SYM64"
        private const val MICROSOFT_LINKER_MEMBER = "second linker member"
        private const val NAME_PADDING = '\u0000'
        private const val BSD_WIDE_SYMBOL_TABLE = "__.SYMDEF_64"
        private val BSD_SYMBOL_TABLES =
            setOf("__.SYMDEF", "__.SYMDEF SORTED", BSD_WIDE_SYMBOL_TABLE, "$BSD_WIDE_SYMBOL_TABLE SORTED")

        private fun storedLengthOf(name: String, size: Long): Long {
            val appendedName = if (name.length > NAME_FIELD_LENGTH || name.contains(' ')) name.length else 0
            val length = HEADER_LENGTH + appendedName + size
            return length + length % 2
        }
    }
}
