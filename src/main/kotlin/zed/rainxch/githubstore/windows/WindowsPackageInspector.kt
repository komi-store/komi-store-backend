package zed.rainxch.githubstore.windows

import java.io.ByteArrayInputStream
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.zip.DataFormatException
import java.util.zip.Inflater

enum class PackageVerdict { APP, CLI, NONE }

fun interface PackageSource {
    // Exactly `length` bytes from `offset`, or an IOException.
    suspend fun read(offset: Long, length: Int): ByteArray
}

// Tells a Windows program from any other ZIP by looking inside, without
// downloading it: the ZIP directory sits at the end of the file, and an .exe
// says in its first bytes whether it opens a window (subsystem 2) or runs in a
// terminal (3). An MSIX is a ZIP too, and Windows only installs a signed one.
// Says nothing about whether a program is safe.
//
// The bytes come from strangers' releases, so every offset and length read from
// them is bounds-checked and every buffer has a cap.
object WindowsPackageInspector {

    private const val TAIL_SIZE = 22 + 0xFFFF
    private const val MAX_DIRECTORY_SIZE = 8 * 1024 * 1024
    private const val END_OF_DIRECTORY = 0x06054B50L
    private const val END_OF_DIRECTORY_64 = 0x06064B50L
    private const val DIRECTORY_ENTRY = 0x02014B50L
    private const val DIRECTORY_ENTRY_SIZE = 46
    private const val LOCAL_HEADER_SIZE = 30

    // Room for a local extra field, which the directory does not describe.
    private const val LOCAL_EXTRA_ROOM = 1024

    private const val PROGRAM_HEAD_SIZE = 8 * 1024
    private const val MAX_SIGNATURE_SIZE = 256 * 1024
    private const val MAX_PROGRAMS_OPENED = 4

    // Far above any real path. ZIP allows 64 KB, which would let one file keep
    // the name checks busy for minutes.
    private const val MAX_NAME_LENGTH = 1024

    private const val DOS_HEADER_SIZE = 64
    private const val PE_SIGNATURE = 0x00004550L
    private const val SUBSYSTEM_OFFSET = 92
    private const val LIBRARY_FLAG = 0x2000
    private const val SUBSYSTEM_WINDOW = 2
    private const val SUBSYSTEM_TERMINAL = 3

    // Programs that ship next to an app and are not the app.
    private val helperProgram = Regex(
        "(^|/)unins|crashpad|crash.?report|crash.?handler|vc_?redist|dotnet[^/]{0,40}install|createdump|elevate|" +
            "squirrel|updater?\\.exe$|notification_helper|chrome_proxy",
        RegexOption.IGNORE_CASE,
    )

    suspend fun inspect(name: String, size: Long, source: PackageSource): PackageVerdict =
        try {
            val entries = readDirectory(size, source)
            if (name.endsWith(".zip", ignoreCase = true)) inspectZip(entries, size, source)
            else inspectMsix(entries, size, source)
        } catch (_: MalformedArchiveException) {
            PackageVerdict.NONE
        }

    private suspend fun inspectZip(entries: List<Entry>, size: Long, source: PackageSource): PackageVerdict {
        val programs = entries.filter {
            it.name.length <= MAX_NAME_LENGTH && it.name.endsWith(".exe", ignoreCase = true) && it.size > 0 &&
                !helperProgram.containsMatchIn(it.name)
        }
        val topLevel = programs.minOfOrNull { it.depth } ?: 0
        val likeliest = programs
            .filter { it.depth <= topLevel + 1 }
            .sortedWith(compareBy<Entry> { it.depth }.thenByDescending { it.size })
            .take(MAX_PROGRAMS_OPENED)

        var verdict = PackageVerdict.NONE
        for (program in likeliest) {
            val head = readEntry(program, PROGRAM_HEAD_SIZE, size, source) ?: continue
            when (subsystemOf(head)) {
                SUBSYSTEM_WINDOW -> return PackageVerdict.APP
                SUBSYSTEM_TERMINAL -> verdict = PackageVerdict.CLI
            }
        }
        val holdsInstaller = entries.any { it.name.endsWith(".msi", ignoreCase = true) }
        return if (verdict == PackageVerdict.NONE && holdsInstaller) PackageVerdict.APP else verdict
    }

    private suspend fun inspectMsix(entries: List<Entry>, size: Long, source: PackageSource): PackageVerdict {
        val signature = entries.firstOrNull { it.name.equals("AppxSignature.p7x", ignoreCase = true) }
            ?.let { readEntry(it, MAX_SIGNATURE_SIZE, size, source) }
            ?: return PackageVerdict.NONE
        return if (isIssuedByAnAuthority(signature)) PackageVerdict.APP else PackageVerdict.NONE
    }

    // "PKCX" followed by a PKCS #7 signature. A developer's self-signed
    // certificate is its own issuer; Windows refuses those until the user
    // installs the certificate by hand.
    private fun isIssuedByAnAuthority(signature: ByteArray): Boolean {
        if (signature.size <= 4) return false
        val certificates = try {
            CertificateFactory.getInstance("X.509")
                .generateCertificates(ByteArrayInputStream(signature, 4, signature.size - 4))
        } catch (_: CertificateException) {
            return false
        }
        return certificates.filterIsInstance<X509Certificate>()
            .any { it.subjectX500Principal != it.issuerX500Principal }
    }

    private fun subsystemOf(head: ByteArray): Int? {
        if (head.size < DOS_HEADER_SIZE || head[0] != 'M'.code.toByte() || head[1] != 'Z'.code.toByte()) return null
        val start = head.uint32(60)
        if (start > head.size - SUBSYSTEM_OFFSET - 2) return null
        val pe = start.toInt()
        if (head.uint32(pe) != PE_SIGNATURE) return null
        if (head.uint16(pe + 22) and LIBRARY_FLAG != 0) return null
        return head.uint16(pe + SUBSYSTEM_OFFSET)
    }

    private class Entry(
        val name: String,
        val nameLength: Int,
        val isEncrypted: Boolean,
        val method: Int,
        val compressedSize: Long,
        val size: Long,
        val offset: Long,
    ) {
        val depth: Int = name.count { it == '/' }
    }

    private suspend fun readDirectory(size: Long, source: PackageSource): List<Entry> {
        val tailStart = maxOf(0L, size - TAIL_SIZE)
        val tail = source.read(tailStart, (size - tailStart).toInt())
        val end = tail.lastIndexOf(END_OF_DIRECTORY, before = tail.size)
        var length = tail.uint32(end + 12)
        var offset = tail.uint32(end + 16)
        if (tail.uint16(end + 10) == 0xFFFF || length == 0xFFFFFFFFL || offset == 0xFFFFFFFFL) {
            val end64 = tail.lastIndexOf(END_OF_DIRECTORY_64, before = end)
            length = tail.uint64(end64 + 40)
            offset = tail.uint64(end64 + 48)
        }
        if (length !in 1..MAX_DIRECTORY_SIZE || offset < 0 || offset > size - length) throw MalformedArchiveException()

        val directory = if (offset >= tailStart) {
            val from = (offset - tailStart).toInt()
            tail.copyOfRange(from, from + length.toInt())
        } else {
            source.read(offset, length.toInt())
        }
        return parseEntries(directory)
    }

    private fun parseEntries(directory: ByteArray): List<Entry> = buildList {
        var at = 0
        while (at + DIRECTORY_ENTRY_SIZE <= directory.size && directory.uint32(at) == DIRECTORY_ENTRY) {
            val nameLength = directory.uint16(at + 28)
            val nameStart = at + DIRECTORY_ENTRY_SIZE
            if (nameStart + nameLength > directory.size) throw MalformedArchiveException()
            add(
                Entry(
                    name = String(directory, nameStart, nameLength, Charsets.UTF_8).replace('\\', '/'),
                    nameLength = nameLength,
                    isEncrypted = directory.uint16(at + 8) and 1 != 0,
                    method = directory.uint16(at + 10),
                    compressedSize = directory.uint32(at + 20),
                    size = directory.uint32(at + 24),
                    offset = directory.uint32(at + 42),
                )
            )
            at = nameStart + nameLength + directory.uint16(at + 30) + directory.uint16(at + 32)
        }
    }

    // The first `limit` unpacked bytes of an entry, or null when it can't be read.
    private suspend fun readEntry(entry: Entry, limit: Int, fileSize: Long, source: PackageSource): ByteArray? {
        if (entry.isEncrypted) return null
        val header = LOCAL_HEADER_SIZE + entry.nameLength + LOCAL_EXTRA_ROOM
        val length = minOf(header + minOf(entry.compressedSize, limit.toLong()), fileSize - entry.offset)
        if (length <= LOCAL_HEADER_SIZE) return null
        val raw = source.read(entry.offset, length.toInt())
        val start = LOCAL_HEADER_SIZE + raw.uint16(26) + raw.uint16(28)
        val end = minOf(raw.size.toLong(), start + entry.compressedSize).toInt()
        if (start >= end) return null
        return when (entry.method) {
            0 -> raw.copyOfRange(start, minOf(end, start + limit))
            8 -> inflate(raw, start, end, limit)
            else -> null
        }
    }

    private fun inflate(raw: ByteArray, start: Int, end: Int, limit: Int): ByteArray? {
        val inflater = Inflater(true)
        return try {
            inflater.setInput(raw, start, end - start)
            val out = ByteArray(limit)
            var filled = 0
            while (filled < limit) {
                val count = inflater.inflate(out, filled, limit - filled)
                if (count == 0) break
                filled += count
            }
            out.copyOf(filled)
        } catch (_: DataFormatException) {
            null
        } finally {
            inflater.end()
        }
    }

    private class MalformedArchiveException : Exception()

    private fun ByteArray.lastIndexOf(signature: Long, before: Int): Int {
        for (at in minOf(before, size - 4) downTo 0) if (uint32(at) == signature) return at
        throw MalformedArchiveException()
    }

    private fun ByteArray.uint16(at: Int): Int = unsigned(at, bytes = 2).toInt()

    private fun ByteArray.uint32(at: Int): Long = unsigned(at, bytes = 4)

    private fun ByteArray.uint64(at: Int): Long = unsigned(at, bytes = 8)

    private fun ByteArray.unsigned(at: Int, bytes: Int): Long {
        if (at < 0 || at > size - bytes) throw MalformedArchiveException()
        var value = 0L
        for (i in bytes - 1 downTo 0) value = (value shl 8) or (this[at + i].toLong() and 0xFF)
        return value
    }
}
