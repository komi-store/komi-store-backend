package zed.rainxch.githubstore.ranking

import kotlin.math.exp

/**
 * Feed-v2 rotation memory. A gentle multiplier in [floor, 1] applied to a
 * repo's whole score so the feed walks the eligible quality pool across days
 * instead of re-showing the same top slice every day.
 *
 * Two terms, because least-recently-shown alone does not round-robin a tail
 * (simulation in the design brief: a recency-only multiplier left ~750/2000
 * repos permanently un-surfaceable):
 *  - recency_term   = 1 − exp(−daysSinceShown / TAU)  → recovers after a show
 *  - frequency_term = 1 / (1 + shownCount)            → least-FREQUENTLY-shown
 *
 * shownCount fades (see [faded]). A lifetime count only grows, so after a few
 * months it is large for every good repo and the term stops telling them apart.
 *
 * FLOOR keeps a recently/often-shown repo at ≥ FLOOR of its score, so the best
 * repos still recur (they only yield to equally-good but less-shown peers, never
 * to junk — junk fails the eligibility gate and never reaches scoring). FLOOR is
 * NOT an absolute quality guarantee: a demoted repo stays ahead only of peers
 * within 1/FLOOR× of its score; that is intended rotation, not a violated
 * invariant.
 *
 * Global, not per-user: callers key exposure on (repo_id, platform) only, so this
 * never touches the anonymous, CDN-shared feed invariant.
 */
object CooldownFactor {

    // 0.6 brings a repo back to the top after about 5 days. Lower gives more
    // variety, but some days open with much weaker repos.
    val floor: Double =
        System.getenv("FEED_COOLDOWN_FLOOR")?.toDoubleOrNull()?.takeIf { it in 0.0..1.0 } ?: 0.6

    // Recency recovery time-constant. 4.5 → ~14 days to recover ~95% of the
    // recency term. Override via FEED_COOLDOWN_TAU_DAYS.
    val tauDays: Double =
        System.getenv("FEED_COOLDOWN_TAU_DAYS")?.toDoubleOrNull()?.takeIf { it > 0.0 } ?: 4.5

    // 14 days without a showing cut a count to 37%.
    const val FADE_DAYS = 14.0

    fun faded(count: Double, days: Int): Double = count * exp(-days / FADE_DAYS)

    /**
     * @param daysSinceShown days since this repo last led the feed for this
     *   platform (FeedService.FEED_SHOWN_SIZE), or null if it never has.
     * @param shownCount how many times it has been shown, faded to today.
     * @return multiplier in [floor, 1]; 1.0 for a never-shown repo.
     */
    fun factor(daysSinceShown: Int?, shownCount: Double): Double {
        if (daysSinceShown == null) return 1.0
        val recency = 1.0 - exp(-daysSinceShown.coerceAtLeast(0).toDouble() / tauDays)
        val frequency = 1.0 / (1.0 + shownCount.coerceAtLeast(0.0))
        return floor + (1.0 - floor) * (0.5 * recency + 0.5 * frequency)
    }
}
