package zed.rainxch.githubstore.db

import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import org.jetbrains.exposed.sql.Database
import org.jetbrains.exposed.sql.transactions.TransactionManager
import org.jetbrains.exposed.sql.transactions.transaction
import org.junit.Assume.assumeTrue
import org.testcontainers.DockerClientFactory
import org.testcontainers.containers.PostgreSQLContainer
import zed.rainxch.githubstore.feed.FeedCandidateService
import zed.rainxch.githubstore.ingest.GitHubOwner
import zed.rainxch.githubstore.ingest.GitHubRelease
import zed.rainxch.githubstore.ingest.GitHubRepo
import zed.rainxch.githubstore.ingest.GitHubSearchClient
import zed.rainxch.githubstore.ingest.VelocityAggregationWorker
import zed.rainxch.githubstore.model.FeedCandidatesResponse
import zed.rainxch.githubstore.ranking.CooldownFactor
import zed.rainxch.githubstore.reviews.InMemoryReviewStore
import zed.rainxch.githubstore.reviews.RepoRatings
import zed.rainxch.githubstore.routes.feedCandidateRoutes
import zed.rainxch.githubstore.windows.PackageVerdict
import zed.rainxch.githubstore.windows.PostgresWindowsPackageStore
import zed.rainxch.githubstore.windows.WindowsPackageFile
import zed.rainxch.githubstore.windows.WindowsPackageLookup
import zed.rainxch.githubstore.windows.WindowsPackages
import java.sql.Connection
import java.sql.DriverManager
import java.time.LocalDate
import java.time.ZoneOffset
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

// Executes the actual FeedRepository pool SQL and SearchRepository sort SQL
// against a real Postgres. The WHERE-glue 500 (#29) — `WHEREtrending_score`
// — slipped past CI because every SQL string only fails when a real planner
// parses it; the FeedAssembler unit tests never touch the DB. This closes
// that gap for the whole query surface that feeds the feed + search.
//
// Reports SKIPPED (via JUnit Assume) — not a silent no-op PASS — when no
// Docker daemon is reachable, so a misconfigured runner can't masquerade as
// green. A local `./gradlew test` without Docker shows these as skipped. CI
// runners always have Docker, so the smoke runs there for real.
class FeedRepositoryIntegrationTest {

    private var container: PostgreSQLContainer<*>? = null
    private val dockerAvailable: Boolean by lazy {
        runCatching { DockerClientFactory.instance().isDockerAvailable }.getOrDefault(false)
    }

    @BeforeTest
    fun setUp() {
        // assumeTrue aborts setUp + the test (reported SKIPPED) when Docker is
        // absent; tearDown still runs (container is null → no-op stop).
        assumeTrue("Docker not available — skipping DB-integration smoke", dockerAvailable)
        // Assign before start() so a start() failure still leaves a handle for
        // tearDown to stop (Ryuk is the backstop, but don't rely on it alone).
        container = PostgreSQLContainer("postgres:17-alpine")
        container!!.start()
        // Exposed caches the manager per thread, so without this the first
        // transaction goes to the previous test's stopped container.
        TransactionManager.resetCurrent(null)
        Database.connect(
            url = container!!.jdbcUrl,
            driver = "org.postgresql.Driver",
            user = container!!.username,
            password = container!!.password,
        )
        DatabaseFactory.runMigrations()
        seed()
    }

    @AfterTest
    fun tearDown() {
        container?.stop()
    }

    @Test
    fun `feed pools execute without SQL errors and respect filters`() {
        val feed = FeedRepository()
        runBlocking {
            // Each call would throw PSQLException on a malformed query — the
            // exact failure mode of #29. Reaching the asserts means the SQL
            // parsed and ran.
            val trending = feed.trendingPool(platform = null)
            val releases = feed.releasesPool(platform = null)
            val gems = feed.gemsPool(platform = null)
            val popular = feed.popularPool(platform = null)

            // Seeded data: trending/popular rows have their scores; gems row
            // is in the 50–800 star band with a recent release.
            assertTrue(trending.any { it.fullName == "a/trending" }, "trending pool missed its row")
            assertTrue(popular.any { it.fullName == "b/popular" }, "popular pool missed its row")
            assertTrue(gems.any { it.fullName == "c/gem" }, "gems pool missed its row")
            assertTrue(releases.any { it.fullName == "d/fresh" }, "releases pool missed its fresh row")

            // Platform filter must also parse + apply.
            val androidTrending = feed.trendingPool(platform = "android")
            assertTrue(androidTrending.all { it.hasInstallersAndroid }, "platform filter leaked a non-android row")
        }
    }

    @Test
    fun `search sort paths execute without SQL errors`() {
        val search = SearchRepository()
        runBlocking {
            // Browse mode (empty query) + every non-relevance sort + both
            // directions. These are the exact ORDER BY strings #711 reworked.
            for (sort in listOf("stars", "releases", "updated")) {
                for (order in listOf("asc", "desc")) {
                    val rows = search.search(query = "", platform = null, sort = sort, order = order, limit = 10)
                    assertTrue(rows.size >= 1, "sort=$sort order=$order returned nothing on seeded data")
                }
            }
            // Text-match path with relevance. The tsv_search trigger indexes
            // full_name + description + topics (NOT name), so the query must
            // hit a description word, not the repo name. "discoverable" stems
            // to 'discover' and is seeded into row 1's description.
            val matched = search.search(query = "discoverable", platform = null, sort = "relevance", limit = 10)
            assertTrue(matched.isNotEmpty(), "relevance search found no match for a seeded description term")
        }
    }

    // ── feed-v2: eligible-set gate + exposure ledger ──────────────────────

    @Test
    fun `eligiblePool applies the quality gate and surfaces never-shown cooldown state`() {
        val feed = FeedRepository()
        val today = LocalDate.now(ZoneOffset.UTC).toEpochDay().toInt()
        runBlocking {
            val ids = feed.eligiblePool(platform = "android", todayEpochDay = today).map { it.repo.id }.toSet()
            // Eligible android rows: 1 (release 2d) and 3 (5d).
            assertTrue(1L in ids, "eligible android repo 1 missing from the pool")
            assertTrue(3L in ids, "eligible android repo 3 missing from the pool")
            // Gate exclusions — each would otherwise qualify.
            assertTrue(5L !in ids, "archived repo leaked past the gate")
            assertTrue(6L !in ids, "stale-release (>365d) repo leaked past the gate")
            assertTrue(7L !in ids, "zero-signal (0 stars, 0 downloads) repo leaked past the gate")

            val r1 = feed.eligiblePool("android", today).first { it.repo.id == 1L }
            assertEquals(null, r1.daysSinceShown, "never-shown repo must report null daysSinceShown")
            assertEquals(0.0, r1.shownCount, "never-shown repo must report shownCount 0")
        }
    }

    @Test
    fun `recordExposure is day-gated, idempotent, and masked from same-day reads`() {
        val feed = FeedRepository()
        val today = LocalDate.now(ZoneOffset.UTC).toEpochDay().toInt()
        runBlocking {
            feed.recordExposure("android", listOf(1L, 3L), today)

            // eligiblePool reads the state from before today's own write, so it
            // does NOT feed today's ranking — intraday rebuilds stay stable.
            val sameDay = feed.eligiblePool("android", today).first { it.repo.id == 1L }
            assertEquals(null, sameDay.daysSinceShown, "today's exposure must be invisible to today's read")
            assertEquals(1, shownCountOf(1L, "android"), "first exposure should set shown_count = 1")

            // Second same-day write must be a no-op (the < today guard).
            feed.recordExposure("android", listOf(1L), today)
            assertEquals(1, shownCountOf(1L, "android"), "same-day re-write inflated shown_count")

            // A later day sees the repo as shown one day ago.
            val nextDay = feed.eligiblePool("android", today + 1).first { it.repo.id == 1L }
            assertEquals(1, nextDay.daysSinceShown, "next-day read should age cooldown by one day")
            assertEquals(CooldownFactor.faded(1.0, days = 1), nextDay.shownCount, 1e-6, "yesterday's showing counts, slightly faded")
        }
    }

    @Test
    fun `a rebuild later in the day ranks a shown repo like the first build did`() {
        val feed = FeedRepository()
        val today = LocalDate.now(ZoneOffset.UTC).toEpochDay().toInt()
        fun inputs() = runBlocking {
            feed.eligiblePool("android", today).first { it.repo.id == 1L }.let { it.daysSinceShown to it.shownCount }
        }
        runBlocking {
            for (daysAgo in listOf(5, 2, 1)) feed.recordExposure("android", listOf(1L), today - daysAgo)
            val firstBuild = inputs()
            feed.recordExposure("android", listOf(1L), today)
            val rebuild = inputs()

            assertEquals(1, firstBuild.first)
            assertEquals(firstBuild.first, rebuild.first)
            assertEquals(firstBuild.second, rebuild.second, 1e-5)
        }
    }

    @Test
    fun `a capped pool keeps the best repos, not the oldest`() {
        val today = LocalDate.now(ZoneOffset.UTC).toEpochDay().toInt()
        val pool = runBlocking { FeedRepository().eligiblePool(platform = null, todayEpochDay = today, limit = 2) }
        // search_score: 1 = 0.8, 2 = 0.85, 3 = 0.6, 4 = 0.4.
        assertEquals(listOf(1L, 2L), pool.map { it.repo.id })
        val best = runBlocking { FeedRepository().eligiblePool(platform = null, todayEpochDay = today, limit = 1) }
        assertEquals(listOf(2L), best.map { it.repo.id })
    }

    @Test
    fun `the feed knows how old a release is`() {
        val today = LocalDate.now(ZoneOffset.UTC).toEpochDay().toInt()
        val pool = runBlocking { FeedRepository().eligiblePool("android", today) }
        assertEquals(mapOf(1L to 2, 3L to 5), pool.associate { it.repo.id to it.repo.releaseRecency })
        assertEquals(mapOf(1L to 2, 3L to 5), pool.associate { it.repo.id to it.daysSinceRelease })

        // The rank uses the age on the feed's day, not at the moment of the build.
        val tomorrow = runBlocking { FeedRepository().eligiblePool("android", today + 1) }
        assertEquals(mapOf(1L to 3, 3L to 6), tomorrow.associate { it.repo.id to it.daysSinceRelease })
    }

    @Test
    fun `the list for all platforms leaves out repos with nothing to install`() {
        execute(
            "INSERT INTO repos (id, full_name, owner, name, html_url, stars, forks, download_count, latest_release_date) " +
                "VALUES (300, 'n/library', 'n', 'library', 'https://github.com/n/library', 90000, 1, 0, NOW() - INTERVAL '1 day')"
        )
        val today = LocalDate.now(ZoneOffset.UTC).toEpochDay().toInt()
        val pool = runBlocking { FeedRepository().eligiblePool(platform = null, todayEpochDay = today) }
        assertEquals(setOf(1L, 2L, 3L, 4L), pool.map { it.repo.id }.toSet())
    }

    @Test
    fun `coverageStats reports eligible count and rotation health`() {
        val feed = FeedRepository()
        val today = LocalDate.now(ZoneOffset.UTC).toEpochDay().toInt()
        runBlocking {
            // Both eligible android repos surfaced once, two days ago.
            feed.recordExposure("android", listOf(1L, 3L), today - 2)

            val stats = feed.coverageStats("android", today)
            assertEquals("android", stats.platform)
            // Eligible android rows: 1 and 3 (5 archived, 6 stale, 7 no-signal excluded).
            assertEquals(2L, stats.eligibleCount, "gate should count exactly the 2 eligible android repos")
            assertEquals(2L, stats.distinctSurfaced14d, "both surfaced within the 14d window")
            assertEquals(1.0, stats.coverageRatio, "2 of 2 eligible surfaced")
            assertEquals(2L, stats.surfacedOnce30d, "both shown exactly once inside the 30d window")
            assertEquals(1.0, stats.eliteShareTop10, "top-10 holds all shows when only 2 repos surfaced")
        }
    }

    @Test
    fun `eliteShareTop10 falls below one when more than ten repos surface`() {
        val feed = FeedRepository()
        val today = LocalDate.now(ZoneOffset.UTC).toEpochDay().toInt()
        // 12 eligible windows repos (ids 100-111), each surfaced exactly once.
        // With a flat distribution the top-10 hold 10 of 12 shows → share 10/12,
        // which the 2-repo fixture (always 1.0) cannot exercise.
        transaction {
            val conn = TransactionManager.current().connection.connection as java.sql.Connection
            conn.createStatement().use { st ->
                for (id in 100L..111L) {
                    st.execute(
                        "INSERT INTO repos (id, full_name, owner, name, description, html_url, stars, forks, " +
                            "download_count, latest_release_date, topics, " +
                            "has_installers_android, has_installers_windows, has_installers_macos, has_installers_linux) " +
                            "VALUES ($id, 'w/$id', 'w', 'r$id', 'win repo', 'https://github.com/w/$id', 100, 1, " +
                            "500, NOW() - INTERVAL '3 days', ARRAY['x'], false, true, false, false)"
                    )
                }
            }
        }
        runBlocking {
            for (id in 100L..111L) feed.recordExposure("windows", listOf(id), today - 1)

            val stats = feed.coverageStats("windows", today)
            assertEquals(12L, stats.distinctSurfaced14d, "all 12 inserted repos surfaced in the window")
            assertEquals(10.0 / 12.0, stats.eliteShareTop10, 1e-9, "top-10 of 12 flat shows = 10/12")
            assertTrue(stats.eliteShareTop10 < 1.0, "concentration must drop below 1.0 with >10 surfaced repos")
        }
    }

    // ── Windows apps in a ZIP or MSIX (V24) ───────────────────────────────

    // 201 window app, 202 command-line tool, 203 window app that also ships a .dmg.
    private fun seedWindowsPackages() = transaction {
        val conn = TransactionManager.current().connection.connection as java.sql.Connection
        conn.createStatement().use { st ->
            for ((id, kind, macos) in listOf(
                Triple(201, "app", false), Triple(202, "cli", false), Triple(203, "app", true),
            )) {
                st.execute(
                    "INSERT INTO repos (id, full_name, owner, name, description, html_url, stars, forks, " +
                        "download_count, latest_release_date, topics, has_installers_macos, windows_package) " +
                        "VALUES ($id, 'p/$id', 'p', 'p$id', 'zipped tool', 'https://github.com/p/$id', 100, 1, " +
                        "500, NOW() - INTERVAL '3 days', ARRAY['x'], $macos, " +
                        "'{\"kind\": \"$kind\", \"tag\": \"v1\", \"publishedAt\": null}')"
                )
                st.execute(
                    "INSERT INTO repo_categories (repo_id, category, platform, rank) " +
                        "VALUES ($id, 'trending', 'windows', $id)"
                )
            }
        }
    }

    @Test
    fun `the feed takes window apps in a package and leaves command-line tools out`() {
        seedWindowsPackages()
        val today = LocalDate.now(ZoneOffset.UTC).toEpochDay().toInt()
        fun pool(platform: String?) = runBlocking {
            FeedRepository().eligiblePool(platform, today).map { it.repo.id }.filter { it > 200 }.toSet()
        }
        assertEquals(setOf(201L, 203L), pool("windows"))
        assertEquals(setOf(201L, 203L), pool(null))
        assertEquals(setOf(203L), pool("macos"))
        runBlocking { FeedRepository().coverageStats("windows", today) }
    }

    @Test
    fun `candidates are good apps for the platform, scored by its own release`() {
        seedWindowsPackages()
        execute(
            """
            INSERT INTO repos (id, full_name, owner, name, description, html_url, stars, forks, download_count,
                latest_release_date, topics, has_installers_android, has_installers_windows, platform_releases)
            SELECT id, 'q/' || id, 'q', 'q' || id, description, 'https://github.com/q/' || id, stars, 1, downloads,
                NOW(), ARRAY['x'], true, true, '{"android": {"tag": "v1", "publishedAt": "2020-01-01T00:00:00Z"}}'
            FROM (VALUES
                (301, 'few stars', 49, 5000),
                (302, 'few downloads', 400, 99),
                (303, NULL, 400, 5000),
                (304, 'nobody downloads it', 20000, 300),
                (305, 'an nsfw gallery', 400, 5000),
                (306, 'a good one', 400, 5000)
            ) AS v (id, description, stars, downloads)
            """.trimIndent()
        )
        val feed = FeedRepository()
        val today = LocalDate.now(ZoneOffset.UTC).toEpochDay().toInt()
        fun candidates(platform: String?, windowsPackages: Boolean = false) = runBlocking {
            feed.candidateSignals(platform, today, windowsPackages).associateBy { it.id }
        }

        assertEquals(setOf(1L, 3L, 306L), candidates("android").keys)
        assertTrue(candidates("android").getValue(306).daysSinceRelease > 2_000, "the old Android build counted as fresh")
        assertEquals(0, candidates("windows").getValue(306).daysSinceRelease)

        assertEquals(setOf(2L, 306L), candidates("windows").keys)
        assertEquals(setOf(2L, 306L, 201L, 203L), candidates("windows", windowsPackages = true).keys)
        assertTrue(201L !in candidates(null).keys && 203L in candidates(null).keys)

        execute("UPDATE repos SET windows_package = replace(windows_package, 'null', '\"2020-01-01T00:00:00Z\"') WHERE id = 201")
        assertTrue(candidates("windows", windowsPackages = true).getValue(201).daysSinceRelease > 2_000, "the old ZIP counted as fresh")

        assertEquals(setOf(1L, 306L), runBlocking { feed.reposByIds(listOf(1, 306, 999)) }.map { it.id }.toSet())
    }

    @Test
    fun `the candidate routes send only what the app needs`() = testApplication {
        seedWindowsPackages()
        application {
            install(ContentNegotiation) { json(Json { encodeDefaults = true }) }
            routing {
                feedCandidateRoutes(FeedCandidateService(FeedRepository()), RepoRatings(InMemoryReviewStore(), enabled = false))
            }
        }

        // Fields without a value are left out, so the reader has to accept that, as the app does.
        val json = Json { explicitNulls = false }
        val android = client.get("/feed/candidates?platform=android")
        assertEquals("public, max-age=900, s-maxage=3600", android.headers[HttpHeaders.CacheControl])
        val items = json.decodeFromString<FeedCandidatesResponse>(android.bodyAsText()).items
        assertEquals(setOf(1L, 3L), items.map { it.repo.id }.toSet())
        assertEquals(listOf("privacy", "android"), items.first { it.repo.id == 1L }.repo.topics)
        assertTrue("null" !in android.bodyAsText() && "updatedAt" !in android.bodyAsText(), android.bodyAsText())

        val windows = client.get("/feed/candidates?platform=windows&windows_packages=true").bodyAsText()
        val zipped = json.decodeFromString<FeedCandidatesResponse>(windows).items.first { it.repo.id == 201L }.repo
        assertTrue(zipped.hasInstallersWindows)
        assertEquals("v1", zipped.latestReleaseTag)

        assertEquals(HttpStatusCode.OK, client.get("/feed/topics?platform=android").status)
        assertEquals(HttpStatusCode.BadRequest, client.get("/feed/candidates?platform=ios").status)
        assertEquals(HttpStatusCode.BadRequest, client.get("/feed/topics?platform=ios").status)
    }

    @Test
    fun `search and categories return packages only to callers that ask`() {
        seedWindowsPackages()
        fun found(windowsPackages: Boolean) = runBlocking {
            SearchRepository().search("zipped", platform = "windows", windowsPackages = windowsPackages)
        }
        assertEquals(emptySet(), found(windowsPackages = false).map { it.id }.toSet())
        assertEquals(setOf(201L, 202L, 203L), found(windowsPackages = true).map { it.id }.toSet())
        assertEquals("v1", found(windowsPackages = true).first().windowsPackage?.tag)
        // Without a platform the limit applies after the packages are gone.
        val everywhere = runBlocking { SearchRepository().search("zipped", platform = null, limit = 1) }
        assertEquals(listOf(203L), everywhere.map { it.id })

        fun category(windowsPackages: Boolean) = runBlocking {
            RepoRepository().findByCategory("trending", "windows", windowsPackages = windowsPackages).map { it.id }.toSet()
        }
        assertEquals(emptySet(), category(windowsPackages = false))
        assertEquals(setOf(201L, 202L, 203L), category(windowsPackages = true))
    }

    @Test
    fun `a lookup that learned nothing keeps the package a repo has`() {
        seedWindowsPackages()
        val client = GitHubSearchClient(MeilisearchClient(), WindowsPackages())
        fun storedAfter(lookup: WindowsPackageLookup) = runBlocking {
            client.persist(
                GitHubSearchClient.RepoWithRelease(
                    repo = GitHubRepo(201, "p201", "p/201", GitHubOwner("p"), htmlUrl = "https://github.com/p/201"),
                    release = GitHubRelease(tagName = "v2"),
                    platformFlags = emptyMap(),
                    windowsPackage = lookup,
                )
            )
            RepoRepository().findByOwnerAndName("p", "p201")?.windowsPackage?.tag
        }
        assertEquals("v1", storedAfter(WindowsPackageLookup(found = null, isComplete = false)))
        assertEquals(null, storedAfter(WindowsPackageLookup(found = null, isComplete = true)))
    }

    @Test
    fun `the check store remembers answers and gives up on a file after three failures`() {
        val store = PostgresWindowsPackageStore()
        val files = (1L..3L).map { WindowsPackageFile(it, "app$it.zip", "https://github.com/x/$it", 1000) }
        runBlocking {
            store.save(files[0], PackageVerdict.APP)
            store.recordFailure(files[1])
            repeat(3) { store.recordFailure(files[2]) }

            assertEquals(mapOf(1L to PackageVerdict.APP), store.verdicts(listOf(1, 2, 3)))
            assertEquals(listOf(files[1]), store.queued(limit = 10))

            store.save(files[1], PackageVerdict.NONE)
            assertEquals(emptyList(), store.queued(limit = 10))
            assertEquals(PackageVerdict.NONE, store.verdicts(listOf(2))[2L])
        }
    }

    private fun shownCountOf(repoId: Long, platform: String): Int = transaction {
        val conn = TransactionManager.current().connection.connection as java.sql.Connection
        conn.prepareStatement("SELECT shown_count FROM feed_exposure WHERE repo_id = ? AND platform = ?").use { ps ->
            ps.setLong(1, repoId)
            ps.setString(2, platform)
            ps.executeQuery().use { rs -> if (rs.next()) rs.getInt(1) else -1 }
        }
    }

    @Test
    fun `dailyStars is the trailing 1-day snapshot star delta, null without history`() {
        val today = LocalDate.now(ZoneOffset.UTC).toEpochDay().toInt()
        // repo 1: 100 stars on the prior snapshot, 130 today → daily_stars 30.
        // repo 3: only today's snapshot → no prior → daily_stars stays NULL.
        transaction {
            val conn = TransactionManager.current().connection.connection as java.sql.Connection
            conn.createStatement().use { st ->
                st.execute(
                    "INSERT INTO repo_daily_snapshot (repo_id, snapshot_date, stars, download_count) VALUES " +
                        "(1, (NOW() AT TIME ZONE 'UTC')::date - 1, 100, 0), " +
                        "(1, (NOW() AT TIME ZONE 'UTC')::date, 130, 0), " +
                        "(3, (NOW() AT TIME ZONE 'UTC')::date, 50, 0)"
                )
            }
        }
        runBlocking {
            // The worker computes GREATEST(today - prev, 0) into repos.daily_stars.
            zed.rainxch.githubstore.ingest.VelocityAggregationWorker().runOnce()
            val pool = FeedRepository().eligiblePool(platform = "android", todayEpochDay = today)
            assertEquals(30, pool.first { it.repo.id == 1L }.repo.dailyStars, "repo 1: 130 - 100 = 30")
            assertEquals(null, pool.first { it.repo.id == 3L }.repo.dailyStars, "repo 3: single snapshot → null")
        }
    }

    @Test
    fun `velocity waits for the day's snapshot and is computed once`() {
        val worker = VelocityAggregationWorker()
        val today = "(NOW() AT TIME ZONE 'UTC')::date"
        execute("INSERT INTO repo_daily_snapshot (repo_id, snapshot_date, stars, download_count) VALUES (1, $today - 7, 100, 1000)")
        runBlocking {
            assertEquals(false, worker.runOnce(), "there is no snapshot for today yet")

            execute("INSERT INTO repo_daily_snapshot (repo_id, snapshot_date, stars, download_count) VALUES (1, $today, 170, 8000)")
            assertEquals(true, worker.runOnce())
            val repo = FeedRepository().eligiblePool("android", LocalDate.now(ZoneOffset.UTC).toEpochDay().toInt())
                .first { it.repo.id == 1L }
            assertEquals(10.0, repo.starVelocityEwma!!, 1e-6)
            assertEquals(1000.0, repo.dlVelocityEwma!!, 1e-6)

            assertEquals(false, worker.runOnce(), "today's velocity is already there")
        }
    }

    // In production the fetcher and requests write to `repos` all day, and the
    // pool runs at REPEATABLE READ.
    @Test
    fun `velocity survives a repo changing while it runs`() {
        val today = "(NOW() AT TIME ZONE 'UTC')::date"
        execute(
            "INSERT INTO repo_daily_snapshot (repo_id, snapshot_date, stars, download_count) VALUES " +
                "(1, $today - 1, 100, 0), (1, $today, 130, 0)"
        )
        val manager = TransactionManager.manager
        manager.defaultIsolationLevel = Connection.TRANSACTION_REPEATABLE_READ
        manager.defaultMaxAttempts = 1

        val postgres = container!!
        DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { other ->
            other.autoCommit = false
            other.createStatement().use { it.execute("UPDATE repos SET stars = 131 WHERE id = 1") }
            runBlocking {
                val run = async(Dispatchers.IO) { VelocityAggregationWorker().runOnce() }
                withTimeout(20_000) { while (!isBlockedOnALock()) delay(50) }
                other.commit()
                assertEquals(true, run.await())
            }
        }
        val todayEpochDay = LocalDate.now(ZoneOffset.UTC).toEpochDay().toInt()
        val repo = runBlocking { FeedRepository().eligiblePool("android", todayEpochDay) }.first { it.repo.id == 1L }.repo
        assertEquals(30, repo.dailyStars)
        assertEquals(131, repo.stargazersCount)
    }

    // Requests that refresh a repo wait for its row, so the job may only hold a
    // few at a time. This connection stops it at the last repo to look.
    @Test
    fun `velocity frees the repos it is done with while it still runs`() {
        val today = "(NOW() AT TIME ZONE 'UTC')::date"
        seedSnapshots(repos = 500)
        val postgres = container!!
        DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { other ->
            other.autoCommit = false
            other.createStatement().use { it.execute("UPDATE repos SET stars = 1 WHERE id = 10500") }
            runBlocking {
                val run = async(Dispatchers.IO) { VelocityAggregationWorker().runOnce() }
                withTimeout(20_000) { while (!isBlockedOnALock()) delay(50) }
                val free = countRows("SELECT id FROM repos WHERE id > 10000 FOR UPDATE SKIP LOCKED")
                other.commit()
                assertEquals(true, run.await())
                assertTrue(free >= 300, "only $free of 500 repos were free")
            }
        }
        assertEquals(500, countRows("SELECT id FROM repos WHERE id > 10000 AND daily_stars = 5"))
        assertEquals(500, countRows("SELECT 1 FROM repo_daily_snapshot WHERE snapshot_date = $today AND star_velocity_ewma > 0"))
    }

    // With the statistics of days ago the planner expects one row for today, and
    // the job needs minutes instead of seconds.
    @Test
    fun `velocity tells the planner about the day's snapshot`() {
        execute("ALTER TABLE repo_daily_snapshot SET (autovacuum_enabled = off)")
        seedSnapshots(repos = 500)

        assertEquals(true, runBlocking { VelocityAggregationWorker().runOnce() })

        val plan = "EXPLAIN SELECT * FROM repo_daily_snapshot WHERE snapshot_date = (NOW() AT TIME ZONE 'UTC')::date"
        val expectedRows = transaction {
            val conn = TransactionManager.current().connection.connection as Connection
            conn.createStatement().use { st ->
                st.executeQuery(plan).use { rs ->
                    rs.next()
                    Regex("rows=(\\d+)").find(rs.getString(1))!!.groupValues[1].toInt()
                }
            }
        }
        assertTrue(expectedRows in 250..1_000, "the planner expects $expectedRows rows for today")
    }

    // Eight days of snapshots for repos that gain 5 stars a day. The planner's statistics
    // stop at yesterday, as they do in production when the job starts.
    private fun seedSnapshots(repos: Int) {
        val today = "(NOW() AT TIME ZONE 'UTC')::date"
        execute(
            "INSERT INTO repos (id, full_name, owner, name, html_url) " +
                "SELECT 10000 + i, 'o/r' || i, 'o', 'r' || i, 'https://github.com/o/r' || i FROM generate_series(1, $repos) i"
        )
        val snapshots = { days: String ->
            "INSERT INTO repo_daily_snapshot (repo_id, snapshot_date, stars, download_count) " +
                "SELECT 10000 + i, $today - d, 100 - 5 * d, 0 FROM generate_series(1, $repos) i, generate_series($days) d"
        }
        execute(snapshots("1, 7"))
        execute("ANALYZE repo_daily_snapshot")
        execute(snapshots("0, 0"))
    }

    private fun countRows(sql: String): Int {
        val postgres = container!!
        return DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { conn ->
            conn.createStatement().use { st ->
                st.executeQuery(sql).use { rs ->
                    var rows = 0
                    while (rs.next()) rows++
                    rows
                }
            }
        }
    }

    private fun isBlockedOnALock(): Boolean {
        val postgres = container!!
        return DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { conn ->
            conn.createStatement().use { st ->
                st.executeQuery("SELECT COUNT(*) FROM pg_stat_activity WHERE wait_event_type = 'Lock'").use { rs ->
                    rs.next() && rs.getInt(1) > 0
                }
            }
        }
    }

    private fun execute(sql: String) {
        transaction {
            val conn = TransactionManager.current().connection.connection as Connection
            conn.createStatement().use { it.execute(sql) }
        }
    }

    private fun seed() = transaction {
        val conn = TransactionManager.current().connection.connection as java.sql.Connection
        // Minimal rows that land in each pool. tsv_search is trigger-populated
        // from full_name + description + topics (not name). Row 1's description
        // carries "discoverable" so the relevance text-match assertion has a
        // deterministic hit independent of how full_name tokenizes.
        //
        // Rows 5-7 carry NO trending/popularity/search score so they stay out of
        // the legacy pools (keeping those tests unchanged) and exist only to
        // exercise the feed-v2 eligibility gate: 5 archived, 6 stale, 7 no signal.
        conn.createStatement().use { st ->
            st.execute(
                """
                INSERT INTO repos (id, full_name, owner, name, description, html_url, stars, forks,
                    trending_score, popularity_score, search_score, download_count,
                    latest_release_date, topics,
                    has_installers_android, has_installers_windows, has_installers_macos, has_installers_linux)
                VALUES
                  (1, 'a/trending', 'a', 'trending', 'a discoverable privacy tool', 'https://github.com/a/trending', 5000, 10,
                    0.9, 0.5, 0.8, 100000, NOW() - INTERVAL '2 days', ARRAY['privacy','android'],
                    true, false, false, false),
                  (2, 'b/popular', 'b', 'popular', 'popular ai assistant', 'https://github.com/b/popular', 9000, 20,
                    0.4, 0.95, 0.85, 500000, NOW() - INTERVAL '20 days', ARRAY['ai'],
                    false, true, false, false),
                  (3, 'c/gem', 'c', 'gem', 'a hidden notes app', 'https://github.com/c/gem', 300, 5,
                    NULL, NULL, 0.6, 2000, NOW() - INTERVAL '5 days', ARRAY['notes'],
                    true, false, false, true),
                  (4, 'd/fresh', 'd', 'fresh', 'fresh messaging client', 'https://github.com/d/fresh', 1200, 8,
                    0.3, 0.2, 0.4, 8000, NOW() - INTERVAL '1 day', ARRAY['messaging'],
                    false, false, true, false),
                  (5, 'e/arch', 'e', 'arch', 'archived android tool', 'https://github.com/e/arch', 1000, 1,
                    NULL, NULL, NULL, 5000, NOW() - INTERVAL '2 days', ARRAY['x'],
                    true, false, false, false),
                  (6, 'f/stale', 'f', 'stale', 'stale android tool', 'https://github.com/f/stale', 1000, 1,
                    NULL, NULL, NULL, 5000, NOW() - INTERVAL '400 days', ARRAY['x'],
                    true, false, false, false),
                  (7, 'g/nosig', 'g', 'nosig', 'no signal android tool', 'https://github.com/g/nosig', 0, 0,
                    NULL, NULL, NULL, 0, NOW() - INTERVAL '2 days', ARRAY['x'],
                    true, false, false, false)
                """.trimIndent()
            )
            // Mark row 5 archived (default is FALSE for every other row).
            st.execute("UPDATE repos SET archived = TRUE WHERE id = 5")
        }
    }
}
