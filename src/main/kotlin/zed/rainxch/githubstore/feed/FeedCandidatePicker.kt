package zed.rainxch.githubstore.feed

import zed.rainxch.githubstore.db.CandidateSignals
import java.util.SplittableRandom
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.ln1p
import kotlin.math.min
import kotlin.math.pow

// The scores the app ranks with. They hold nothing about the reader.
data class ScoredCandidate(
    val id: Long,
    // How established and maintained the app is, 0 to 1.
    val quality: Double,
    // How fast it grows for its size. 0 when it gains too few stars to tell.
    val rising: Double,
    // Quality that fades within days of a release.
    val fresh: Double,
)

/**
 * Chooses the day's apps for the on-device feed: the fastest growing, the best
 * fresh releases, and a draw from every good app that changes each day. The draw
 * is what lets an app nobody talks about reach the people it suits.
 *
 * Pure, and the same for everyone on the same day.
 */
object FeedCandidatePicker {

    const val SIZE = 1_500

    fun pick(apps: List<CandidateSignals>, epochDay: Long, size: Int = SIZE): List<ScoredCandidate> {
        val scored = apps.map { it to score(it) }
        val share = size / 5
        val rising = scored.filter { (_, s) -> s.rising > 0 }.sortedByDescending { (_, s) -> s.rising }.take(share)
        val fresh = scored.filter { (app, _) -> app.daysSinceRelease <= FRESH_DAYS }
            .sortedByDescending { (_, s) -> s.quality }
            .take(share)
        val draw = scored.sortedByDescending { (_, s) -> drawKey(s, epochDay) }
        return (rising + fresh + draw).map { (_, s) -> s }.distinctBy { it.id }.take(size)
    }

    // Topics that can tell apps apart. One that a single app uses matches nothing,
    // and one that a tenth of them use ("android") says nothing.
    fun distinctiveTopics(apps: List<CandidateSignals>): Map<Long, List<String>> {
        val uses = HashMap<String, Int>()
        apps.forEach { app -> app.topics.forEach { uses.merge(it, 1, Int::plus) } }
        val most = apps.size * MAX_TOPIC_SHARE
        return apps
            .associate { app -> app.id to app.topics.filter { uses.getValue(it) in 2..most.toInt() } }
            .filterValues { it.isNotEmpty() }
    }

    // Not SearchScore: there a release fades in 90 days and only a million stars
    // count fully, which pushes good small apps down. Here they should get a turn.
    internal fun score(app: CandidateSignals): ScoredCandidate {
        val stars = min(1.0, ln1p(app.stars.toDouble()) / ln1p(FULL_STARS))
        val downloads = min(1.0, ln1p(app.downloads.toDouble()) / ln1p(FULL_DOWNLOADS))
        val quality = 0.45 * stars + 0.35 * downloads + 0.20 * exp(-app.daysSinceRelease / 180.0)
        val rising = if (app.stars < RISING_MIN_STARS || app.starsPerDay < RISING_MIN_STARS_PER_DAY) {
            0.0
        } else {
            ln1p(app.starsPerDay * 7) / ln1p(app.stars.toDouble()) +
                0.5 * ln1p(app.downloadsPerDay * 7) / ln1p(app.downloads + 1.0)
        }
        return ScoredCandidate(app.id, quality, rising, fresh = quality * exp(-app.daysSinceRelease / 7.0))
    }

    // Weighted draw without replacement (Efraimidis and Spirakis): the top n keys
    // are a random n where better apps come up more often.
    private fun drawKey(app: ScoredCandidate, epochDay: Long): Double {
        val random = SplittableRandom(app.id * 31 + epochDay).nextDouble().coerceAtLeast(Double.MIN_VALUE)
        return ln(random) / (0.2 + app.quality).pow(1.5)
    }

    private const val FRESH_DAYS = 14
    private const val FULL_STARS = 30_000.0
    private const val FULL_DOWNLOADS = 1_000_000.0
    private const val RISING_MIN_STARS = 100
    private const val RISING_MIN_STARS_PER_DAY = 3.0
    private const val MAX_TOPIC_SHARE = 0.08
}
