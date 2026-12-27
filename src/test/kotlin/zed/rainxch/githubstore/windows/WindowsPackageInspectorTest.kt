package zed.rainxch.githubstore.windows

import kotlinx.coroutines.runBlocking
import java.io.IOException
import java.util.zip.ZipEntry
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTimedValue

class WindowsPackageInspectorTest {

    private fun inspect(bytes: ByteArray, name: String = "app-windows.zip") = runBlocking {
        WindowsPackageInspector.inspect(name, bytes.size.toLong(), BytesSource(bytes))
    }

    private val text = "hello".toByteArray()

    @Test
    fun `a program with a window makes an app`() {
        assertEquals(PackageVerdict.APP, inspect(zipOf("readme.txt" to text, "App/App.exe" to program(WINDOW))))
        assertEquals(PackageVerdict.APP, inspect(zipOf("App.exe" to program(WINDOW), method = ZipEntry.STORED)))
    }

    @Test
    fun `a program that runs in a terminal makes a command-line tool`() {
        assertEquals(PackageVerdict.CLI, inspect(zipOf("tool.exe" to program(TERMINAL), "LICENSE" to text)))
    }

    @Test
    fun `one window is enough next to command-line tools`() {
        val zip = zipOf("cli.exe" to program(TERMINAL), "bin/app.exe" to program(WINDOW))
        assertEquals(PackageVerdict.APP, inspect(zip))
    }

    @Test
    fun `other archives are not Windows programs`() {
        assertEquals(PackageVerdict.NONE, inspect(zipOf("book/chapter1.html" to text, "book/cover.jpg" to text)))
        assertEquals(PackageVerdict.NONE, inspect(zipOf("mod/plugin.dll" to program(WINDOW, isLibrary = true))))
        assertEquals(PackageVerdict.NONE, inspect(zipOf("fake.exe" to text)))
        assertEquals(PackageVerdict.NONE, inspect(zipOf("renamed.exe" to program(WINDOW, isLibrary = true))))
    }

    @Test
    fun `helper programs do not decide`() {
        val zip = zipOf(
            "unins000.exe" to program(WINDOW),
            "crashpad_handler.exe" to program(WINDOW),
            "server.exe" to program(TERMINAL),
        )
        assertEquals(PackageVerdict.CLI, inspect(zip))
    }

    @Test
    fun `programs buried deeper than the main one do not decide`() {
        val zip = zipOf("tool.exe" to program(TERMINAL), "a/b/c/demo.exe" to program(WINDOW))
        assertEquals(PackageVerdict.CLI, inspect(zip))
    }

    @Test
    fun `an installer inside a zip makes an app`() {
        assertEquals(PackageVerdict.APP, inspect(zipOf("setup/App.msi" to text)))
    }

    @Test
    fun `an msix without a certificate from an authority does not install`() {
        val manifest = "AppxManifest.xml" to text
        assertEquals(PackageVerdict.NONE, inspect(zipOf(manifest, "App.exe" to program(WINDOW)), "app.msix"))
        assertEquals(
            PackageVerdict.NONE,
            inspect(zipOf(manifest, "AppxSignature.p7x" to "PKCXnot a signature".toByteArray()), "app.msix"),
        )
    }

    @Test
    fun `reads a small part of a large file`() {
        val padding = Random(1).nextBytes(3_000_000)
        val zip = zipOf("data.bin" to padding, "App.exe" to program(WINDOW), "more.bin" to padding)
        val source = BytesSource(zip)
        val verdict = runBlocking { WindowsPackageInspector.inspect("app.zip", zip.size.toLong(), source) }
        assertEquals(PackageVerdict.APP, verdict)
        assertTrue(source.bytesRead < 100_000, "read ${source.bytesRead} bytes")
    }

    // The files are strangers' uploads: nothing in them may crash the check or
    // make it read outside the file.
    @Test
    fun `damaged files never fail`() {
        val zip = zipOf("a.txt" to text, "App/App.exe" to program(WINDOW), "tool.exe" to program(TERMINAL))
        val random = Random(42)
        repeat(20_000) {
            val damaged = zip.copyOf()
            // The directory and the end record, where the offsets are.
            repeat(1 + random.nextInt(6)) {
                damaged[damaged.size - 1 - random.nextInt(250)] = random.nextInt().toByte()
            }
            inspect(damaged)
        }
        for (length in listOf(1, 21, 22, 100, zip.size / 2)) inspect(zip.copyOf(length))
    }

    @Test
    fun `endless names cost no time`() {
        val zip = zipOf("dotnet".repeat(10_000) + ".exe" to program(WINDOW), "tool.exe" to program(TERMINAL))
        val (verdict, time) = measureTimedValue { inspect(zip) }
        assertEquals(PackageVerdict.CLI, verdict)
        assertTrue(time < 5.seconds, "took $time")
    }

    @Test
    fun `a failed read is not a verdict`() {
        val zip = zipOf("App.exe" to program(WINDOW))
        val failure = runCatching {
            runBlocking {
                WindowsPackageInspector.inspect("app.zip", zip.size.toLong()) { _, _ -> throw IOException("timeout") }
            }
        }.exceptionOrNull()
        assertTrue(failure is IOException)
    }
}
