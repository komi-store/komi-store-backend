package zed.rainxch.githubstore.ingest

import io.sentry.Sentry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.jetbrains.exposed.sql.transactions.TransactionManager
import org.jetbrains.exposed.sql.transactions.experimental.newSuspendedTransaction
import org.slf4j.LoggerFactory
import zed.rainxch.githubstore.ranking.VelocityScore
import java.sql.Connection
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes

/**
 * Computes per-repo star/download velocity (EWMA of the daily rate of change)
 * from repo_daily_snapshot and writes star_velocity_ewma / dl_velocity_ewma
 * back onto today's snapshot row. This is the feed-v2 momentum signal — the
 * leading "what's hot now" indicator, all public-data, zero client telemetry.
 *
 * SQL gathers the inputs (today's totals, the totals one window ago, the prior
 * EWMA) in a single windowed query; the math lives in VelocityScore so the
 * formula stays centralized and unit-tested. Repos without a snapshot at least
 * one window old are skipped (EWMA stays NULL) — the feed scorer COALESCEs a
 * null velocity to its static fallback, so a brand-new or history-less repo is
 * never penalised, just ranked on totals until its series matures.
 *
 * Idempotent within a UTC day: re-running recomputes the same per-day delta
 * (same snapshots) against the same prior EWMA, so the written value converges.
 */
class VelocityAggregationWorker(
    private val supervisor: WorkerSupervisor? = null,
) {
    private val log = LoggerFactory.getLogger(VelocityAggregationWorker::class.java)
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    private val startupDelay = 30.minutes

    // Hourly, because the fetcher writes the day's snapshot around 03:10 UTC and
    // a 24h loop can sit just before that for weeks. A cycle with nothing to do
    // ends after one cheap query (see isDue).
    private val cycleInterval = 1.hours
    private val writeChunkSize = 1_000
    private val windowDays = VelocityScore.velocityWindowDays

    // Distinct from the other workers (911_001..911_006 + 911_008 retention) so
    // it runs concurrently; only collides with another replica of itself.
    private val advisoryLockId: Long = 911_007L

    fun start(): Job = scope.launch {
        delay(startupDelay)
        while (true) {
            try {
                if (tryRunCycle()) {
                    supervisor?.recordTick(WORKER_NAME)
                }
            } catch (e: Exception) {
                log.error("Velocity aggregation cycle failed", e)
                Sentry.captureException(e)
            }
            delay(cycleInterval)
        }
    }.also { supervisor?.register(WORKER_NAME, it) }

    // Re-entry point for ad-hoc / operator execution.
    suspend fun runOnce(): Boolean = tryRunCycle()

    // Operator on-demand daily_stars fill: runs ONLY the trailing-24h star delta
    // (not the full velocity cycle), returns the number of repos whose value
    // changed. Idempotent, so it needs no advisory lock: a concurrent scheduled
    // cycle just writes the same values.
    suspend fun runDailyStarsNow(): Int = writeDailyStars()

    // The star delta comes before the velocity, because written velocity marks
    // the day as done (see isDue).
    private suspend fun tryRunCycle(): Boolean {
        if (!inTransaction(::isDue)) return false
        val started = System.currentTimeMillis()
        val dailyStarsWritten = writeDailyStars()
        return inTransaction { conn -> writeVelocity(conn, dailyStarsWritten, started) }
    }

    /**
     * One transaction pairs `pg_try_advisory_xact_lock` with the read + write.
     * Xact-scoped locks release automatically at COMMIT, so the lock and the
     * write never disagree — unlike a session-scoped `pg_try_advisory_lock`,
     * which Hikari leaks back into the pool on transaction exit (see
     * FdroidSeedWorker). Holding both the SELECT and the UPDATEs in one
     * transaction is fine here: a once-daily pass over ~50k rows of
     * repo_daily_snapshot, a table only the fetcher writes (once/day), so
     * contention is negligible. Nothing in it may write to `repos`.
     */
    private fun writeVelocity(conn: Connection, dailyStarsWritten: Int, started: Long): Boolean {
        val locked = conn.prepareStatement("SELECT pg_try_advisory_xact_lock(?)").use { ps ->
            ps.setLong(1, advisoryLockId)
            ps.executeQuery().use { rs -> rs.next() && rs.getBoolean(1) }
        }
        if (!locked) {
            log.info("VelocityAggregation skipped: advisory lock held by another instance")
            return false
        }
        // Another instance may have finished since tryRunCycle looked.
        if (!isDue(conn)) return false
        val inputs = readInputs(conn)
        if (inputs.isEmpty()) {
            log.info("VelocityAggregation: daily_stars updated for {} repos; no snapshot >={}d old yet for velocity — skipping EWMA", dailyStarsWritten, windowDays)
            return true
        }
        val scored = inputs.map { row ->
            val starVel = VelocityScore.ewmaStep(row.prevStarEwma, VelocityScore.perDay(row.curStars, row.pastStars, row.daysBetween))
            val dlVel = VelocityScore.ewmaStep(row.prevDlEwma, VelocityScore.perDay(row.curDownloads, row.pastDownloads, row.daysBetween))
            ScoredVelocity(row.repoId, starVel, dlVel)
        }
        val written = writeAll(conn, scored)
        val elapsed = System.currentTimeMillis() - started
        log.info("VelocityAggregation cycle: {} repos scored, {} velocity rows, {} daily_stars, {} ms", scored.size, written, dailyStarsWritten, elapsed)
        return true
    }

    // READ COMMITTED because the fetcher and requests write to `repos` all day.
    // Under the pool's REPEATABLE READ any row they touch meanwhile fails the
    // whole cycle (SQLSTATE 40001).
    private suspend fun <T> inTransaction(block: (Connection) -> T): T = newSuspendedTransaction(
        Dispatchers.IO,
        transactionIsolation = Connection.TRANSACTION_READ_COMMITTED,
    ) {
        block(TransactionManager.current().connection.connection as Connection)
    }

    // Today's snapshot has landed and has no velocity yet.
    private fun isDue(conn: Connection): Boolean =
        conn.prepareStatement(
            """
            SELECT COUNT(*) > 0 AND COUNT(star_velocity_ewma) = 0
            FROM repo_daily_snapshot
            WHERE snapshot_date = (NOW() AT TIME ZONE 'UTC')::date
            """.trimIndent()
        ).use { ps -> ps.executeQuery().use { rs -> rs.next() && rs.getBoolean(1) } }

    // Raw trailing-24h star delta onto repos.daily_stars: today's snapshot stars
    // minus the immediately-prior snapshot's, floored at 0 (an un-star is not
    // negative momentum — same posture as VelocityScore). Repos with <2 snapshots
    // are not in the join, so daily_stars stays NULL ("insufficient history",
    // never 0-as-unknown). Idempotent within the UTC day: the same (today, prev)
    // snapshot pair yields the same delta on re-run.
    //
    // Requests update `repos` too and wait for every row held here. Holding them
    // for a whole cycle took the API down on 2026-12-29, so the slow read comes
    // first and each small step commits.
    private suspend fun writeDailyStars(): Int {
        val changes = inTransaction { conn ->
            refreshStatistics(conn)
            readDailyStarChanges(conn)
        }
        changes.chunked(REPOS_PER_STEP).forEach { step -> inTransaction { conn -> writeStep(conn, step) } }
        return changes.size
    }

    // Autovacuum gets to this table every few days. Until then the planner takes
    // today's 50k rows for a single one, and the queries here need minutes.
    private fun refreshStatistics(conn: Connection) {
        conn.createStatement().use { it.execute("ANALYZE repo_daily_snapshot") }
    }

    private fun readDailyStarChanges(conn: Connection): List<DailyStars> =
        conn.prepareStatement(
            """
            WITH today AS (
                SELECT repo_id, stars
                FROM repo_daily_snapshot
                WHERE snapshot_date = (NOW() AT TIME ZONE 'UTC')::date
            ),
            prev AS (
                SELECT DISTINCT ON (repo_id) repo_id, stars AS prev_stars
                FROM repo_daily_snapshot
                WHERE snapshot_date < (NOW() AT TIME ZONE 'UTC')::date
                ORDER BY repo_id, snapshot_date DESC
            )
            SELECT r.id, GREATEST(t.stars - p.prev_stars, 0) AS daily_stars
            FROM today t
            JOIN prev p ON p.repo_id = t.repo_id
            JOIN repos r ON r.id = t.repo_id
            WHERE r.daily_stars IS DISTINCT FROM GREATEST(t.stars - p.prev_stars, 0)
            ORDER BY r.id
            """.trimIndent()
        ).use { ps ->
            ps.executeQuery().use { rs ->
                buildList { while (rs.next()) add(DailyStars(rs.getLong("id"), rs.getInt("daily_stars"))) }
            }
        }

    private fun writeStep(conn: Connection, step: List<DailyStars>) {
        conn.prepareStatement("UPDATE repos SET daily_stars = ? WHERE id = ?").use { ps ->
            step.forEach { change ->
                ps.setInt(1, change.stars)
                ps.setLong(2, change.repoId)
                ps.addBatch()
            }
            ps.executeBatch()
        }
    }

    private fun readInputs(conn: java.sql.Connection): List<VelocityInput> {
        val out = mutableListOf<VelocityInput>()
        // today  = this UTC day's snapshot row (the one we'll write velocity onto)
        // past   = most recent snapshot on/before (today - window) — the delta baseline
        // prev   = most recent snapshot strictly before today — its EWMA seeds today's
        conn.prepareStatement(
            """
            WITH today AS (
                SELECT repo_id, snapshot_date, stars, download_count
                FROM repo_daily_snapshot
                WHERE snapshot_date = (NOW() AT TIME ZONE 'UTC')::date
            ),
            past AS (
                SELECT DISTINCT ON (repo_id) repo_id, snapshot_date AS past_date,
                       stars AS past_stars, download_count AS past_dl
                FROM repo_daily_snapshot
                WHERE snapshot_date <= ((NOW() AT TIME ZONE 'UTC')::date - make_interval(days => ?))
                ORDER BY repo_id, snapshot_date DESC
            ),
            prev AS (
                SELECT DISTINCT ON (repo_id) repo_id,
                       star_velocity_ewma AS prev_star, dl_velocity_ewma AS prev_dl
                FROM repo_daily_snapshot
                WHERE snapshot_date < (NOW() AT TIME ZONE 'UTC')::date
                ORDER BY repo_id, snapshot_date DESC
            )
            SELECT t.repo_id, t.stars AS cur_stars, t.download_count AS cur_dl,
                   p.past_stars, p.past_dl,
                   (t.snapshot_date - p.past_date) AS days_between,
                   pv.prev_star, pv.prev_dl
            FROM today t
            JOIN past p ON p.repo_id = t.repo_id
            LEFT JOIN prev pv ON pv.repo_id = t.repo_id
            """.trimIndent()
        ).use { ps ->
            ps.setInt(1, windowDays)
            ps.executeQuery().use { rs ->
                while (rs.next()) {
                    out.add(
                        VelocityInput(
                            repoId = rs.getLong("repo_id"),
                            curStars = rs.getLong("cur_stars"),
                            curDownloads = rs.getLong("cur_dl"),
                            pastStars = rs.getLong("past_stars"),
                            pastDownloads = rs.getLong("past_dl"),
                            daysBetween = rs.getInt("days_between"),
                            prevStarEwma = (rs.getObject("prev_star") as? Number)?.toDouble(),
                            prevDlEwma = (rs.getObject("prev_dl") as? Number)?.toDouble(),
                        )
                    )
                }
            }
        }
        return out
    }

    // Writes within the caller's transaction (same connection that holds the
    // xact lock). Batched, flushed every writeChunkSize rows to bound the
    // driver's batch array; all in the one cycle transaction.
    private fun writeAll(conn: java.sql.Connection, scored: List<ScoredVelocity>): Int {
        if (scored.isEmpty()) return 0
        var written = 0
        conn.prepareStatement(
            """
            UPDATE repo_daily_snapshot
            SET star_velocity_ewma = ?, dl_velocity_ewma = ?
            WHERE repo_id = ? AND snapshot_date = (NOW() AT TIME ZONE 'UTC')::date
            """.trimIndent()
        ).use { ps ->
            scored.forEachIndexed { i, s ->
                ps.setFloat(1, s.starVelocity.toFloat())
                ps.setFloat(2, s.dlVelocity.toFloat())
                ps.setLong(3, s.repoId)
                ps.addBatch()
                if ((i + 1) % writeChunkSize == 0) written += ps.executeBatch().sum()
            }
            written += ps.executeBatch().sum()
        }
        return written
    }

    private data class VelocityInput(
        val repoId: Long,
        val curStars: Long,
        val curDownloads: Long,
        val pastStars: Long,
        val pastDownloads: Long,
        val daysBetween: Int,
        val prevStarEwma: Double?,
        val prevDlEwma: Double?,
    )

    private data class DailyStars(val repoId: Long, val stars: Int)

    private data class ScoredVelocity(val repoId: Long, val starVelocity: Double, val dlVelocity: Double)

    companion object {
        const val WORKER_NAME = "velocity-aggregation"
        private const val REPOS_PER_STEP = 200
    }
}
