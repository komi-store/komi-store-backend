package zed.rainxch.githubstore.ingest

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.engine.connector
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.jetbrains.exposed.sql.Database
import org.junit.Assume.assumeTrue
import org.testcontainers.DockerClientFactory
import org.testcontainers.containers.PostgreSQLContainer
import zed.rainxch.githubstore.announcements.AnnouncementsRegistry
import zed.rainxch.githubstore.db.DatabaseFactory
import zed.rainxch.githubstore.db.MeilisearchClient
import zed.rainxch.githubstore.db.RepoRepository
import zed.rainxch.githubstore.db.SearchMissRepository
import zed.rainxch.githubstore.reviews.InMemoryReviewStore
import zed.rainxch.githubstore.reviews.RepoRatings
import zed.rainxch.githubstore.routes.healthRoutes
import zed.rainxch.githubstore.routes.repoRefreshRoutes
import zed.rainxch.githubstore.windows.WindowsPackageLookup
import zed.rainxch.githubstore.windows.WindowsPackages
import java.sql.Connection
import java.sql.DriverManager
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

// What happens to the rest of the API while another connection keeps a `repos`
// row locked. On 2026-12-29 a slow job did that for minutes and nothing
// answered anymore.
//
// SKIPPED (JUnit Assume) when no Docker daemon is reachable. CI always has one.
class LockedRepoIntegrationTest {

    private val client = GitHubSearchClient(MeilisearchClient(), WindowsPackages())

    @BeforeTest
    fun setUp() {
        assumeTrue("Docker not available, skipping", container != null)
        execute("TRUNCATE repos, search_misses CASCADE")
        execute(
            "INSERT INTO repos (id, full_name, owner, name, html_url, daily_stars) " +
                "SELECT i, 'o/r' || i, 'o', 'r' || i, 'https://github.com/o/r' || i, 5 FROM generate_series(1, 3) i"
        )
    }

    // On Netty, because the test host doesn't share a few threads between all calls.
    @Test
    fun `health answers while refreshes wait for a locked repo`() = runBlocking<Unit> {
        val coordinator = RepoRefreshCoordinator(
            refreshUpstream = { _, _ -> GitHubSearchClient.RefreshResult.Ok(fetched(1)) },
            persistFn = client::persist,
            // Not 0: calls at once can claim it out of order, one second apart at most.
            cooldownSeconds = -1,
        )
        val server = embeddedServer(
            Netty,
            configure = {
                connector {
                    host = "127.0.0.1"
                    port = 0
                }
                // As many as in production.
                callGroupSize = 4
            },
        ) {
            install(ContentNegotiation) { json() }
            routing {
                route("/v1") {
                    healthRoutes(MeilisearchClient(), AnnouncementsRegistry())
                    repoRefreshRoutes(coordinator, RepoRepository(), RepoRatings(InMemoryReviewStore(), enabled = false))
                }
            }
        }.start()
        try {
            val api = "http://127.0.0.1:${server.engine.resolvedConnectors().single().port}/v1"
            HttpClient(CIO).use { http ->
                assertEquals(HttpStatusCode.OK, http.get("$api/health").status)

                connect().use { other ->
                    other.lockRepo(1)
                    val refreshes = List(5) { async { http.post("$api/repo/o/r1/refresh") } }
                    awaitBlocked(connections = 4)

                    val health = withTimeoutOrNull(2_000) { http.get("$api/health") }
                    assertNotNull(health, "health did not answer while refreshes waited")
                    assertEquals(HttpStatusCode.OK, health.status)
                    assertEquals(4, blockedConnections(), "the refreshes must still be waiting")

                    other.commit()
                    refreshes.awaitAll().forEach { refresh ->
                        assertEquals(HttpStatusCode.OK, refresh.status)
                        val body = refresh.bodyAsText()
                        assertTrue("\"stargazersCount\":50" in body && "\"dailyStars\":5" in body, body)
                    }
                }
            }
        } finally {
            server.stop(gracePeriodMillis = 0, timeoutMillis = 1_000)
        }
    }

    @Test
    fun `a save that waited keeps the score and package written meanwhile`() = runBlocking<Unit> {
        val written = """{"kind":"app","tag":"v9"}"""
        connect().use { other ->
            other.lockRepo(1)
            val unread = WindowsPackageLookup(found = null, isComplete = false)
            val saving = async { client.persist(fetched(1).copy(windowsPackage = unread)) }
            awaitBlocked()
            other.createStatement().use {
                it.execute("UPDATE repos SET search_score = 0.875, windows_package = '$written' WHERE id = 1")
            }
            other.commit()
            saving.await()
        }
        assertEquals("0.875", query("SELECT search_score FROM repos WHERE id = 1"))
        assertEquals(written, query("SELECT windows_package FROM repos WHERE id = 1"))
        assertEquals("50", query("SELECT stars FROM repos WHERE id = 1"))
    }

    @Test
    fun `a locked repo holds up no other repo of the same search`() = runBlocking<Unit> {
        connect().use { other ->
            other.lockRepo(2)
            val saving = async { client.ingest(listOf(fetched(1), fetched(2), fetched(3))) }
            awaitBlocked()
            assertEquals("50", query("SELECT stars FROM repos WHERE id = 1 FOR UPDATE NOWAIT"))
            // One wait of 2.5 seconds, not one for each of Exposed's three attempts.
            assertEquals(2, withTimeout(5_000) { saving.await() })
        }
        assertEquals("50,0,50", query("SELECT string_agg(stars::text, ',' ORDER BY id) FROM repos"))
    }

    @Test
    fun `searches that miss at once all count, and one that can't be counted fails nothing`() = runBlocking<Unit> {
        val misses = SearchMissRepository()
        misses.logMiss("nothing like it")
        connect().use { other ->
            other.autoCommit = false
            val lock = "SELECT 1 FROM search_misses FOR UPDATE"
            other.createStatement().use { it.execute(lock) }
            val counting = List(3) { async { misses.logMiss("nothing like it") } }
            awaitBlocked(connections = 3)
            other.commit()
            counting.awaitAll()
            assertEquals("4", query("SELECT miss_count FROM search_misses"))

            other.createStatement().use { it.execute(lock) }
            misses.logMiss("nothing like it")
        }
        assertEquals("4", query("SELECT miss_count FROM search_misses"))
    }

    @Test
    fun `the score job skips the chunk with a locked repo and saves the next`() = runBlocking<Unit> {
        execute(
            "INSERT INTO repos (id, full_name, owner, name, html_url) " +
                "SELECT i, 'o/r' || i, 'o', 'r' || i, 'https://github.com/o/r' || i FROM generate_series(4, 1500) i"
        )
        connect().use { other ->
            other.lockRepo(1)
            SignalAggregationWorker(MeilisearchClient()).runCycle()
        }
        assertEquals("1001", query("SELECT MIN(id) FROM repos WHERE search_score IS NOT NULL"))
        assertEquals("500", query("SELECT COUNT(*) FROM repos WHERE search_score IS NOT NULL"))
    }

    @Test
    fun `the refresh job goes on after a locked repo`() = runBlocking<Unit> {
        val json = headersOf(HttpHeaders.ContentType, "application/json")
        val gitHub = MockEngine { request ->
            val path = request.url.encodedPath
            if (path.endsWith("/releases")) {
                val releases = """[{"tag_name":"v1","published_at":"2026-12-01T00:00:00Z","assets":[{"name":"app.apk"}]}]"""
                respond(releases, headers = json)
            } else {
                val name = path.substringAfterLast('/')
                val repo = """{"id":${name.drop(1)},"name":"$name","full_name":"o/$name","owner":{"login":"o"},""" +
                    """"html_url":"https://github.com/o/$name","stargazers_count":50}"""
                respond(repo, headers = json)
            }
        }
        val client = GitHubSearchClient(MeilisearchClient(), WindowsPackages(), engine = gitHub)
        // The job starts with the oldest.
        execute("UPDATE repos SET indexed_at = NOW() - INTERVAL '1 day' WHERE id = 1")
        connect().use { other ->
            other.lockRepo(1)
            RepoRefreshWorker(client).processBatch()
        }
        assertEquals("0,50,50", query("SELECT string_agg(stars::text, ',' ORDER BY id) FROM repos"))
        assertEquals("1", query("SELECT id FROM repos ORDER BY indexed_at LIMIT 1"), "the next run starts with it")
    }

    // pg_dump holds this lock on every table until the backup is done.
    @Test
    fun `migrations wait for a backup, however long it takes`() = runBlocking<Unit> {
        connect().use { other ->
            other.autoCommit = false
            other.createStatement().use { it.execute("LOCK TABLE repos IN ACCESS SHARE MODE") }
            val migrating = async(Dispatchers.IO) { DatabaseFactory.runMigrations() }
            awaitBlocked()
            val waitingSince = "SELECT xact_start FROM pg_stat_activity WHERE wait_event_type = 'Lock'"
            val first = query(waitingSince)
            delay(3_000)
            // After a timeout, Exposed's next attempt would be waiting by now.
            assertEquals(first, query(waitingSince))
            other.commit()
            migrating.await()
        }
    }

    private fun fetched(id: Long) = GitHubSearchClient.RepoWithRelease(
        repo = GitHubRepo(
            id, "r$id", "o/r$id", GitHubOwner("o"),
            htmlUrl = "https://github.com/o/r$id", stargazersCount = 50,
        ),
        release = GitHubRelease(tagName = "v1"),
        platformFlags = mapOf("android" to true),
    )

    private fun Connection.lockRepo(id: Long) {
        autoCommit = false
        createStatement().use { it.execute("SELECT 1 FROM repos WHERE id = $id FOR UPDATE") }
    }

    private suspend fun awaitBlocked(connections: Int = 1) =
        withTimeout(10_000) { while (blockedConnections() < connections) delay(20) }

    private fun blockedConnections(): Int =
        query("SELECT COUNT(*) FROM pg_stat_activity WHERE wait_event_type = 'Lock'").toInt()

    private fun query(sql: String): String = connect().use { conn ->
        conn.createStatement().use { st -> st.executeQuery(sql).use { rs -> rs.next(); rs.getString(1) } }
    }

    private fun execute(sql: String) {
        connect().use { conn -> conn.createStatement().use { it.execute(sql) } }
    }

    private fun connect(): Connection =
        container!!.let { DriverManager.getConnection(it.jdbcUrl, it.username, it.password) }

    private companion object {
        // One database for the whole class, left to Testcontainers' reaper:
        // Exposed caches its transaction manager per thread (see
        // PostgresReviewStoreIntegrationTest).
        val container: PostgreSQLContainer<*>? by lazy {
            if (!runCatching { DockerClientFactory.instance().isDockerAvailable }.getOrDefault(false)) return@lazy null
            PostgreSQLContainer("postgres:17-alpine").apply {
                start()
                Database.connect(DatabaseFactory.hikari(jdbcUrl, username, password))
                DatabaseFactory.runMigrations()
            }
        }
    }
}
