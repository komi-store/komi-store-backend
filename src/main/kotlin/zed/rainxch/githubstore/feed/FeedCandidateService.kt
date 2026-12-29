package zed.rainxch.githubstore.feed

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.slf4j.LoggerFactory
import zed.rainxch.githubstore.db.FeedRepository
import zed.rainxch.githubstore.model.FeedCandidate
import zed.rainxch.githubstore.model.RepoResponse
import zed.rainxch.githubstore.model.forCaller
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.concurrent.ConcurrentHashMap

// Builds what the app needs to rank For You on the device: the day's candidates
// and the topics of every good app. Same for every caller, so the CDN serves
// nearly all of it and the server never learns who likes what.
class FeedCandidateService(private val feedRepository: FeedRepository) {

    private val log = LoggerFactory.getLogger(FeedCandidateService::class.java)

    data class DailyCandidates(
        val items: List<FeedCandidate>,
        val topics: Map<Long, List<String>>,
        val rotation: String,
        val generatedAt: String,
        val builtAtMs: Long,
    )

    private val cache = ConcurrentHashMap<String, DailyCandidates>()
    private val buildLock = Mutex()

    suspend fun daily(platform: String?, windowsPackages: Boolean): DailyCandidates {
        val day = LocalDate.now(ZoneOffset.UTC)
        val key = "${platform ?: "all"}:$windowsPackages:$day"
        cache[key]?.let { if (!it.isStale()) return it }

        return buildLock.withLock {
            val kept = cache[key]
            if (kept != null && !kept.isStale()) return kept
            val built = try {
                build(platform, windowsPackages, day)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Three-hour-old scores beat an error. The callers waiting for the
                // lock get them at once, and the next try comes in a few minutes.
                if (kept == null) throw e
                log.warn("Feed candidates kept: rebuild failed for {}: {}", key, e.toString())
                kept.copy(builtAtMs = System.currentTimeMillis() - REFRESH_INTERVAL_MS + RETRY_INTERVAL_MS)
            }
            cache[key] = built
            cache.keys.removeIf { !it.endsWith(":$day") }
            built
        }
    }

    private suspend fun build(platform: String?, windowsPackages: Boolean, day: LocalDate): DailyCandidates {
        val apps = feedRepository.candidateSignals(platform, day.toEpochDay().toInt(), windowsPackages)
        val picked = FeedCandidatePicker.pick(apps, day.toEpochDay())
        val repos = feedRepository.reposByIds(picked.map { it.id })
            .forCaller(platform, windowsPackages)
            .associateBy { it.id }
        val items = picked.mapNotNull { candidate ->
            val repo = repos[candidate.id] ?: return@mapNotNull null
            FeedCandidate(
                repo = repo.forCard(platform),
                quality = candidate.quality.rounded(),
                rising = candidate.rising.rounded(),
                fresh = candidate.fresh.rounded(),
            )
        }
        log.info("Feed candidates built: platform={} packages={} good={} items={}", platform ?: "all", windowsPackages, apps.size, items.size)
        return DailyCandidates(
            items = items,
            topics = FeedCandidatePicker.distinctiveTopics(apps),
            rotation = day.toString(),
            generatedAt = Instant.now().toString(),
            builtAtMs = System.currentTimeMillis(),
        )
    }

    // Only what a card shows and the ranking reads. The rest would nearly double
    // the download, and Details loads the full repo anyway.
    private fun RepoResponse.forCard(platform: String?): RepoResponse {
        val own = platformReleases?.get(platform)
        return copy(
            description = description?.take(MAX_DESCRIPTION),
            latestReleaseDate = own?.publishedAt ?: latestReleaseDate,
            latestReleaseTag = own?.tag ?: latestReleaseTag,
            platformReleases = null,
            defaultBranch = null,
            openIssuesCount = 0,
            licenseSpdxId = null,
            licenseName = null,
            license = null,
            releasesUrl = null,
            updatedAt = null,
            createdAt = null,
            pushedAt = null,
            releaseRecency = null,
            releaseRecencyText = null,
            trendingScore = null,
            popularityScore = null,
        )
    }

    private fun Double.rounded() = Math.round(this * 1_000) / 1_000.0

    private fun DailyCandidates.isStale() = System.currentTimeMillis() - builtAtMs > REFRESH_INTERVAL_MS

    private companion object {
        // Same as FeedService: the new-releases job lands every 3 hours.
        const val REFRESH_INTERVAL_MS = 3 * 60 * 60 * 1000L
        const val RETRY_INTERVAL_MS = 5 * 60 * 1000L

        // Cards show a few lines. The longest description in the catalogue has 54,926 characters.
        const val MAX_DESCRIPTION = 300
    }
}
