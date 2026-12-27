package zed.rainxch.githubstore.windows

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import zed.rainxch.githubstore.ingest.GitHubAsset
import zed.rainxch.githubstore.ingest.GitHubRelease
import zed.rainxch.githubstore.model.WindowsPackage
import java.io.IOException
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

class WindowsPackagesTest {

    private class MemoryStore : WindowsPackageStore {
        val saved = ConcurrentHashMap<Long, PackageVerdict>()
        val failures: MutableList<Long> = Collections.synchronizedList(mutableListOf())
        var queue = emptyList<WindowsPackageFile>()

        override suspend fun verdicts(assetIds: List<Long>) = saved.filterKeys { it in assetIds }
        override suspend fun save(file: WindowsPackageFile, verdict: PackageVerdict) { saved[file.assetId] = verdict }
        override suspend fun recordFailure(file: WindowsPackageFile) { failures += file.assetId }
        override suspend fun queued(limit: Int) = queue.take(limit)
    }

    private val store = MemoryStore()
    private val opened: MutableList<String> = Collections.synchronizedList(mutableListOf())

    private fun packages(inspect: suspend (WindowsPackageFile) -> PackageVerdict) =
        WindowsPackages(store) { file ->
            opened += file.name
            inspect(file)
        }

    private var nextId = 1L

    private fun release(tag: String, publishedAt: String, vararg assets: String, prerelease: Boolean = false) =
        GitHubRelease(
            tagName = tag,
            publishedAt = publishedAt,
            prerelease = prerelease,
            assets = assets.map { GitHubAsset(name = it, id = nextId++, size = 1000, downloadUrl = "https://github.com/x") },
        )

    @Test
    fun `opens each file once and remembers the answer`() = runBlocking {
        val releases = listOf(release("v1", "2026-09-01T00:00:00Z", "app-win64.zip", "app-linux.zip", "app-src.zip"))
        val packages = packages { PackageVerdict.APP }

        val first = packages.find(releases, check = true)
        val second = packages.find(releases, check = true)

        assertEquals(WindowsPackage("app", "v1", "2026-09-01T00:00:00Z"), first.found)
        assertEquals(first.found, second.found)
        assertTrue(first.isComplete)
        assertEquals(listOf("app-win64.zip"), opened)
    }

    @Test
    fun `without a check only remembered answers count`() = runBlocking {
        val releases = listOf(release("v1", "2026-09-01T00:00:00Z", "app-win64.zip"))
        val lookup = packages { PackageVerdict.APP }.find(releases, check = false)
        assertNull(lookup.found)
        assertFalse(lookup.isComplete)
        assertTrue(opened.isEmpty())
    }

    @Test
    fun `a new release does not take the app away while its file is being opened`() = runBlocking {
        val old = release("v1", "2026-08-01T00:00:00Z", "app-win64.zip")
        val packages = packages { file -> if (file.assetId != 1L) delay(60_000); PackageVerdict.APP }
        packages.find(listOf(old), check = true)

        val lookup = packages.find(listOf(release("v2", "2026-09-01T00:00:00Z", "app-win64.zip"), old), check = true)

        assertEquals("v1", lookup.found?.tag)
        assertFalse(lookup.isComplete)
    }

    @Test
    fun `skips pre-releases and releases a year behind the newest`() = runBlocking {
        val releases = listOf(
            release("v3-beta", "2026-09-02T00:00:00Z", "app-win64.zip", prerelease = true),
            release("v2", "2026-09-01T00:00:00Z", "app.dmg"),
            release("v1", "2025-08-01T00:00:00Z", "app-win64.zip"),
        )
        val lookup = packages { PackageVerdict.APP }.find(releases, check = true)
        assertNull(lookup.found)
        assertTrue(lookup.isComplete)
        assertTrue(opened.isEmpty())
    }

    @Test
    fun `an app wins over a command-line tool in the same release`() = runBlocking {
        val releases = listOf(release("v1", "2026-09-01T00:00:00Z", "cli-windows.zip", "gui-windows.zip"))
        val lookup = packages { if ("gui" in it.name) PackageVerdict.APP else PackageVerdict.CLI }.find(releases, true)
        assertEquals("app", lookup.found?.kind)
        assertEquals(listOf("gui-windows.zip"), lookup.files)
    }

    @Test
    fun `a command-line tool does not decide while the file next to it is unread`() = runBlocking {
        val releases = listOf(
            release("v2", "2026-09-02T00:00:00Z", "cli-windows.zip", "gui-windows.zip"),
            release("v1", "2026-09-01T00:00:00Z", "gui-windows.zip"),
        )
        store.saved[3L] = PackageVerdict.APP
        val lookup = packages {
            if ("gui" in it.name) throw IOException("timeout") else PackageVerdict.CLI
        }.find(releases, check = true)
        assertEquals(WindowsPackage("app", "v1", "2026-09-01T00:00:00Z"), lookup.found)
        assertFalse(lookup.isComplete)
        assertTrue(lookup.isSettled)
    }

    @Test
    fun `a caller without time left still gets the file opened for the next one`() = runBlocking {
        val releases = listOf(release("v1", "2026-09-01T00:00:00Z", "app-win64.zip"))
        val packages = packages { PackageVerdict.APP }

        val first = packages.find(releases, check = true, wait = Duration.ZERO)
        assertFalse(first.isSettled)

        withTimeout(5.seconds) { while (store.saved.isEmpty()) delay(10) }
        assertEquals("v1", packages.find(releases, check = false).found?.tag)
    }

    @Test
    fun `a database that is down leaves the repo unsettled`() = runBlocking {
        val broken = object : WindowsPackageStore {
            override suspend fun verdicts(assetIds: List<Long>): Map<Long, PackageVerdict> = fail()
            override suspend fun save(file: WindowsPackageFile, verdict: PackageVerdict): Unit = fail()
            override suspend fun recordFailure(file: WindowsPackageFile): Unit = fail()
            private fun fail(): Nothing = throw IOException("no database")
            override suspend fun queued(limit: Int) = (1L..3L).map { WindowsPackageFile(it, "app.zip", "", 1000) }
        }
        val packages = WindowsPackages(broken) { PackageVerdict.APP }
        val lookup = packages.find(listOf(release("v1", "2026-09-01T00:00:00Z", "app-win64.zip")), check = true)
        assertFalse(lookup.isSettled)
        assertEquals(3, packages.checkQueued(limit = 60))
    }

    @Test
    fun `a file that cannot be read is asked again`() = runBlocking {
        val releases = listOf(release("v1", "2026-09-01T00:00:00Z", "app-win64.zip"))
        var online = false
        val packages = packages { if (online) PackageVerdict.APP else throw IOException("timeout") }

        val offline = packages.find(releases, check = true)
        assertNull(offline.found)
        assertFalse(offline.isComplete)
        assertEquals(listOf(1L), store.failures)

        online = true
        assertEquals("v1", packages.find(releases, check = true).found?.tag)
    }

    @Test
    fun `works through the queue even when a file fails`() = runBlocking {
        store.queue = (1L..10L).map { WindowsPackageFile(it, "app$it.zip", "https://github.com/x", 1000) }
        val packages = packages { if (it.assetId == 3L) throw IOException("gone") else PackageVerdict.NONE }
        assertEquals(10, packages.checkQueued(limit = 60))
        assertEquals(9, store.saved.size)
        assertEquals(listOf(3L), store.failures)
    }
}
