package zed.rainxch.githubstore.windows

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import org.slf4j.LoggerFactory
import zed.rainxch.githubstore.ingest.GitHubRelease
import zed.rainxch.githubstore.ingest.PlatformAvailability
import zed.rainxch.githubstore.model.WindowsPackage
import zed.rainxch.githubstore.util.AssetPlatform
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration.Companion.seconds

// `isComplete` is false while a file of the newest release is still unopened, so
// `found` may change on the next call.
class WindowsPackageLookup(val found: WindowsPackage?, val isComplete: Boolean)

// Which release of a repo without an .exe/.msi carries a Windows program in a
// ZIP or MSIX. Every file is opened once; the verdict is stored and shared with
// the fetcher, which queues files here instead of opening them itself.
class WindowsPackages(
    private val store: WindowsPackageStore = PostgresWindowsPackageStore(),
    private val inspect: suspend (WindowsPackageFile) -> PackageVerdict = WindowsPackageReader()::inspect,
) {
    private val log = LoggerFactory.getLogger(WindowsPackages::class.java)
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val inFlight = ConcurrentHashMap<Long, Deferred<PackageVerdict?>>()
    private val gate = Semaphore(permits = 12)

    // `releases` newest-first, as GitHub returns them. With `check`, unknown
    // files of the newest release that has any are opened now; one that takes
    // longer than CHECK_WAIT finishes in the background and counts next time.
    // Until then the previous release that passed still stands for the repo.
    suspend fun find(releases: List<GitHubRelease>, check: Boolean): WindowsPackageLookup {
        val stable = releases.filter { !it.draft && !it.prerelease }
        val candidates = stable
            .filter { !PlatformAvailability.isStale(it, newest = stable.first()) }
            .map { it to filesToOpen(it) }
            .filter { (_, files) -> files.isNotEmpty() }
        if (candidates.isEmpty()) return WindowsPackageLookup(found = null, isComplete = true)

        val known = store.verdicts(candidates.flatMap { (_, files) -> files.map { it.assetId } })
        val newestFiles = candidates.first().second
        val unknown = newestFiles.filter { it.assetId !in known }
        val verdicts = if (check && unknown.isNotEmpty()) known + checkNow(unknown) else known

        return WindowsPackageLookup(
            found = candidates.firstNotNullOfOrNull { (release, files) ->
                val kind = kindOf(files.mapNotNull { verdicts[it.assetId] }) ?: return@firstNotNullOfOrNull null
                WindowsPackage(kind, release.tagName, release.publishedAt)
            },
            isComplete = newestFiles.all { it.assetId in verdicts },
        )
    }

    private fun kindOf(verdicts: List<PackageVerdict>): String? = when {
        PackageVerdict.APP in verdicts -> WindowsPackage.KIND_APP
        PackageVerdict.CLI in verdicts -> WindowsPackage.KIND_CLI
        else -> null
    }

    suspend fun checkQueued(limit: Int): Int {
        val files = store.queued(limit)
        for (batch in files.chunked(QUEUE_CONCURRENCY)) {
            coroutineScope { batch.map { async { checkAndStore(it) } }.awaitAll() }
        }
        return files.size
    }

    private fun filesToOpen(release: GitHubRelease): List<WindowsPackageFile> =
        release.assets
            .mapNotNull { asset -> AssetPlatform.windowsPackageRank(asset.name)?.let { it to asset } }
            .sortedWith(compareBy({ (rank, _) -> rank }, { (_, asset) -> asset.name }))
            .take(MAX_FILES_PER_RELEASE)
            .map { (_, asset) -> WindowsPackageFile(asset.id, asset.name, asset.downloadUrl, asset.size) }

    private suspend fun checkNow(files: List<WindowsPackageFile>): Map<Long, PackageVerdict> {
        val verdicts = ConcurrentHashMap<Long, PackageVerdict>()
        withTimeoutOrNull(CHECK_WAIT) {
            for (file in files) {
                val check = inFlight.computeIfAbsent(file.assetId) {
                    scope.async(start = CoroutineStart.LAZY) {
                        try {
                            gate.withPermit { checkAndStore(file) }
                        } finally {
                            inFlight.remove(file.assetId)
                        }
                    }
                }
                launch { check.await()?.let { verdicts[file.assetId] = it } }
            }
        }
        return verdicts
    }

    private suspend fun checkAndStore(file: WindowsPackageFile): PackageVerdict? =
        try {
            inspect(file).also { store.save(file, it) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.info("Could not open {} (asset {}): {}", file.name, file.assetId, e.message)
            store.recordFailure(file)
            null
        }

    private companion object {
        // Usual worst case: an MSIX, a windowed build and a command-line build.
        const val MAX_FILES_PER_RELEASE = 3
        const val QUEUE_CONCURRENCY = 4

        // Clients give a search 5 seconds in total.
        val CHECK_WAIT = 2.seconds
    }
}
