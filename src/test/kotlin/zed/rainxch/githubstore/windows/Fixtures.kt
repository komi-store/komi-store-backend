package zed.rainxch.githubstore.windows

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

internal const val WINDOW = 2
internal const val TERMINAL = 3

// The first bytes of an .exe, padded with bytes that do not compress so the
// entry is bigger than what the inspector reads.
internal fun program(subsystem: Int, isLibrary: Boolean = false): ByteArray {
    val bytes = ByteArray(40_000) { (it * 31 + it / 7).toByte() }
    ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).apply {
        put(0, 'M'.code.toByte())
        put(1, 'Z'.code.toByte())
        putInt(60, 128)
        putInt(128, 0x00004550)
        putShort(128 + 22, if (isLibrary) 0x2022.toShort() else 0x0022.toShort())
        putShort(128 + 92, subsystem.toShort())
    }
    return bytes
}

internal fun zipOf(vararg entries: Pair<String, ByteArray>, method: Int = ZipEntry.DEFLATED): ByteArray {
    val out = ByteArrayOutputStream()
    ZipOutputStream(out).use { zip ->
        for ((name, content) in entries) {
            zip.putNextEntry(
                ZipEntry(name).apply {
                    this.method = method
                    if (method == ZipEntry.STORED) {
                        size = content.size.toLong()
                        crc = java.util.zip.CRC32().apply { update(content) }.value
                    }
                }
            )
            zip.write(content)
            zip.closeEntry()
        }
    }
    return out.toByteArray()
}

internal class BytesSource(private val bytes: ByteArray) : PackageSource {
    var bytesRead = 0
        private set

    override suspend fun read(offset: Long, length: Int): ByteArray {
        if (offset < 0 || length < 0 || offset + length > bytes.size) {
            throw IOException("Read outside the file: $offset+$length of ${bytes.size}")
        }
        bytesRead += length
        return bytes.copyOfRange(offset.toInt(), offset.toInt() + length)
    }
}
