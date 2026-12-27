package zed.rainxch.githubstore.windows

import io.sentry.Sentry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.slf4j.LoggerFactory
import zed.rainxch.githubstore.ingest.WorkerSupervisor
import kotlin.time.Duration.Companion.minutes

/**
 * Opens the files the fetcher queued in windows_package_checks, so its next run
 * knows which ZIP and MSIX releases are Windows apps.
 *
 * Paced so the first run, which queues thousands of files, does not hammer
 * GitHub's file host: 60 files a minute, 4 at a time. Later runs only queue new
 * releases. No advisory lock: a second instance would at worst open a file twice.
 */
class WindowsPackageWorker(
    private val windowsPackages: WindowsPackages,
    private val supervisor: WorkerSupervisor? = null,
) {
    private val log = LoggerFactory.getLogger(WindowsPackageWorker::class.java)
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    fun start(): Job = scope.launch {
        while (true) {
            delay(CYCLE)
            try {
                val opened = windowsPackages.checkQueued(BATCH_SIZE)
                if (opened > 0) log.info("Windows packages: opened {} queued files", opened)
                supervisor?.recordTick(WORKER_NAME)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.error("Windows package cycle failed", e)
                Sentry.captureException(e)
            }
        }
    }.also { supervisor?.register(WORKER_NAME, it) }

    companion object {
        const val WORKER_NAME = "windows-packages"
        private const val BATCH_SIZE = 60
        private val CYCLE = 1.minutes
    }
}
