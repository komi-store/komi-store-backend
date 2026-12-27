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
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

// `isComplete` is false while a file of the newest release is still unopened, so
// `found` may change on the next call.
data class WindowsPackageLookup(
    val found: WindowsPackage?,
    val isComplete: Boolean,
    // The files of `found`'s release that hold the program.
    val files: List<String> = emptyList(),
) {
    // Unsettled means nothing was learned: what is stored for the repo stays.
    val isSettled: Boolean get() = found != null || isComplete
}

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
    // longer than `wait` finishes in the background and counts next time. Until
    // then the previous release that passed still stands for the repo.
    suspend fun find(
        releases: List<GitHubRelease>,
        check: Boolean,
        wait: Duration = CHECK_WAIT,
    ): WindowsPackageLookup {
        val stable = releases.filter { !it.draft && !it.prerelease }
        val candidates = stable
            .filter { !PlatformAvailability.isStale(it, newest = stable.first()) }
            .map { it to filesToOpen(it) }
            .filter { (_, files) -> files.isNotEmpty() }
        if (candidates.isEmpty()) return WindowsPackageLookup(found = null, isComplete = true)

        val known = try {
            store.verdicts(candidates.flatMap { (_, files) -> files.map { it.assetId } })
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Must not cost a search its GitHub results.
            log.warn("Could not read stored verdicts: {}", e.message)
            return WindowsPackageLookup(found = null, isComplete = false)
        }
        val newestFiles = candidates.first().second
        val unknown = newestFiles.filter { it.assetId !in known }
        val verdicts = if (check && unknown.isNotEmpty()) known + checkNow(unknown, wait) else known

        val isComplete = newestFiles.all { it.assetId in verdicts }

        for ((release, files) in candidates) {
            val verdict = programIn(files.map { verdicts[it.assetId] }) ?: continue
            val kind = if (verdict == PackageVerdict.APP) WindowsPackage.KIND_APP else WindowsPackage.KIND_CLI
            return WindowsPackageLookup(
                found = WindowsPackage(kind, release.tagName, release.publishedAt),
                isComplete = isComplete,
                files = files.filter { verdicts[it.assetId] == verdict }.map { it.name },
            )
        }
        return WindowsPackageLookup(found = null, isComplete = isComplete)
    }

    // Null is a file nobody has opened. It may hold the window app, so a
    // command-line tool next to it does not decide yet.
    private fun programIn(verdicts: List<PackageVerdict?>): PackageVerdict? = when {
        PackageVerdict.APP in verdicts -> PackageVerdict.APP
        null in verdicts -> null
        PackageVerdict.CLI in verdicts -> PackageVerdict.CLI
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

    private suspend fun checkNow(files: List<WindowsPackageFile>, wait: Duration): Map<Long, PackageVerdict> {
        val checks = files.associate { file ->
            val check = inFlight.computeIfAbsent(file.assetId) {
                scope.async(start = CoroutineStart.LAZY) {
                    try {
                        gate.withPermit { checkAndStore(file) }
                    } finally {
                        inFlight.remove(file.assetId)
                    }
                }
            }
            // Here and not by await(), so a caller with no time left still gets
            // the file opened for the next one.
            check.start()
            file.assetId to check
        }
        val verdicts = ConcurrentHashMap<Long, PackageVerdict>()
        withTimeoutOrNull(wait) {
            for ((assetId, check) in checks) launch { check.await()?.let { verdicts[assetId] = it } }
        }
        return verdicts
    }

    private suspend fun checkAndStore(file: WindowsPackageFile): PackageVerdict? {
        val verdict = attempt("open", file) { inspect(file) }
        attempt("store the result for", file) {
            if (verdict == null) store.recordFailure(file) else store.save(file, verdict)
        }
        return verdict
    }

    // Neither the file host nor the database may cost a search its other results.
    private suspend fun <T> attempt(what: String, file: WindowsPackageFile, block: suspend () -> T): T? =
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.info("Could not {} {} (asset {}): {}", what, file.name, file.assetId, e.message)
            null
        }

    private companion object {
        // Usual worst case: an MSIX, a windowed build and a command-line build.
        const val MAX_FILES_PER_RELEASE = 3
        const val QUEUE_CONCURRENCY = 4

        val CHECK_WAIT = 2.seconds
    }
}
