package io.github.jhspetersson.turtlecommander.util

import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.fileTypes.UnknownFileType
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

internal const val TEXT_SNIFF_BYTES = 8192

internal val textFallbackCharset: Charset = runCatching { Charset.forName(System.getProperty("native.encoding")) }
    .getOrNull()
    ?.takeIf { it != Charsets.UTF_8 }
    ?: Charsets.ISO_8859_1

internal fun isBinaryFileName(name: String): Boolean = runCatching {
    val type = FileTypeManager.getInstance().getFileTypeByFileName(name)
    type.isBinary && type !== UnknownFileType.INSTANCE
}.getOrDefault(false)

internal fun sniffTextCharset(head: ByteArray): Charset? {
    if (head.size >= 2) {
        val first = head[0].toInt() and 0xFF
        val second = head[1].toInt() and 0xFF
        if ((first == 0xFE && second == 0xFF) || (first == 0xFF && second == 0xFE)) return Charsets.UTF_16
    }
    return if (head.any { it == 0.toByte() }) null else Charsets.UTF_8
}

internal fun decodeText(bytes: ByteArray, complete: Boolean = true): String? {
    val charset = sniffTextCharset(bytes.copyOf(minOf(bytes.size, TEXT_SNIFF_BYTES))) ?: return null
    return decodeStrictly(bytes, charset, complete) ?: String(bytes, textFallbackCharset)
}

private fun decodeStrictly(bytes: ByteArray, charset: Charset, complete: Boolean): String? {
    val decoder = charset.newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
    val out = CharBuffer.allocate((bytes.size * decoder.maxCharsPerByte()).toInt() + 1)
    if (decoder.decode(ByteBuffer.wrap(bytes), out, complete).isError) return null
    out.flip()
    return out.toString()
}
