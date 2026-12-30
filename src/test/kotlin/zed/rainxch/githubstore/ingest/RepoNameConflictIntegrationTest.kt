package zed.rainxch.githubstore.ingest

import com.sun.net.httpserver.HttpServer
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.runBlocking
import org.jetbrains.exposed.sql.Database
import org.jetbrains.exposed.sql.transactions.TransactionManager
import org.jetbrains.exposed.sql.transactions.transaction
import org.junit.Assume.assumeTrue
import org.testcontainers.DockerClientFactory
import org.testcontainers.containers.PostgreSQLContainer
import zed.rainxch.githubstore.db.DatabaseFactory
import zed.rainxch.githubstore.db.MeilisearchClient
import zed.rainxch.githubstore.routes.platformCandidates
import zed.rainxch.githubstore.routes.runBackfill
import zed.rainxch.githubstore.windows.WindowsPackages
import java.io.IOException
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertTrue

// Saving a repo whose name is still stored under another GitHub id, against a
// real Postgres, a fake GitHub and a fake Meilisearch, and the re-index that such
// a repo used to end.
//
// SKIPPED (JUnit Assume) when no Docker daemon is reachable. CI always has Docker.
class RepoNameConflictIntegrationTest {

    // What GitHub has now: full name to id. Every repo ships one .apk release.
    private val onGitHub = mutableMapOf<String, Long>()

    // What GitHub answers for ids instead of the repo or a 404.
    private var idAnswer: (() -> HttpStatusCode)? = null
    private val askedIds = CopyOnWriteArrayList<Long>()

    // Status and message for names GitHub answers with an error.
    private val refusals = mutableMapOf<String, Pair<HttpStatusCode, String>>()

    private val gitHub = MockEngine { request ->
        val path = request.url.encodedPath
        val json = headersOf(HttpHeaders.ContentType, "application/json")
        if (path.endsWith("/releases")) {
            val releases = """[{"tag_name":"v1","published_at":"2026-12-01T00:00:00Z","assets":[{"name":"app.apk"}]}]"""
            return@MockEngine respond(releases, HttpStatusCode.OK, json)
        }
        val repo = if (path.startsWith("/repositories/")) {
            val id = path.removePrefix("/repositories/").toLong()
            askedIds += id
            idAnswer?.let { return@MockEngine respond("""{"message":"no"}""", it(), json) }
            onGitHub.entries.firstOrNull { it.value == id }
        } else {
            val name = path.removePrefix("/repos/")
            refusals[name]?.let { (status, message) ->
                return@MockEngine respond("""{"message":"$message"}""", status, json)
            }
            onGitHub.entries.firstOrNull { it.key == name }
        }
        if (repo == null) respond("""{"message":"Not Found"}""", HttpStatusCode.NotFound, json)
        else respond(repoJson(repo.value, repo.key), HttpStatusCode.OK, json)
    }

    private val searchRequests = CopyOnWriteArrayList<String>()
    @Volatile private var searchStatus = 202
    private val search = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") { exchange ->
            searchRequests += "${exchange.requestMethod} ${exchange.requestURI.path}"
            exchange.sendResponseHeaders(searchStatus, -1)
            exchange.close()
        }
        start()
    }

    private val client = GitHubSearchClient(
        MeilisearchClient(url = "http://127.0.0.1:${search.address.port}", apiKey = "test"),
        WindowsPackages(),
        engine = gitHub,
    )

    @BeforeTest
    fun setUp() {
        assumeTrue("Docker not available, skipping DB-integration test", database != null)
        sql("TRUNCATE review_repos, repos CASCADE")
    }

    @AfterTest
    fun tearDown() {
        search.stop(0)
    }

    @Test
    fun `a recreated repo replaces the old row and carries nothing over`() {
        store(1, "a/app", score = 0.9)
        sql("INSERT INTO repo_categories (repo_id, category, platform, rank) VALUES (1, 'trending', 'android', 1)")
        sql("INSERT INTO repo_signals (repo_id, updated_at) VALUES (1, NOW())")
        sql(
            "INSERT INTO review_repos (host, github_id, owner, name, review_count, rating_sum, stars_5) " +
                "VALUES ('github.com', 1, 'a', 'app', 1, 5, 1)",
        )
        onGitHub["a/app"] = 10

        save("a/app")

        assertEquals(mapOf(10L to "a/app"), rows())
        assertEquals(0L, count("repo_categories"))
        assertEquals(0L, count("repo_signals"))
        assertEquals(0L, count("repos WHERE search_score > 0.8"), "the old row's score must not reach the new repo")
        assertEquals(1L, count("review_repos WHERE github_id = 1 AND review_count = 1"), "reviews stay with the old id")
        assertEquals(1L, count("review_repos"))
        assertTrue("DELETE /indexes/repos/documents/1" in searchRequests, "$searchRequests")
    }

    @Test
    fun `a renamed repo keeps its row under its current name`() {
        store(1, "a/app", score = 0.9)
        sql("INSERT INTO repo_signals (repo_id, updated_at) VALUES (1, NOW())")
        onGitHub["b/renamed"] = 1
        onGitHub["a/app"] = 10

        save("a/app")

        assertEquals(mapOf(1L to "b/renamed", 10L to "a/app"), rows())
        assertEquals(
            1L,
            count("repos WHERE id = 1 AND owner = 'b' AND name = 'renamed' AND html_url = 'https://github.com/b/renamed'"),
        )
        assertEquals(1L, count("repo_signals WHERE repo_id = 1"))
        assertTrue(searchRequests.none { it.startsWith("DELETE") }, "$searchRequests")
    }

    @Test
    fun `a current name that is stored under another id is freed first`() {
        store(1, "a/app")
        store(2, "b/renamed")
        store(3, "c/moved-on")
        onGitHub["a/app"] = 10
        onGitHub["b/renamed"] = 1
        onGitHub["c/moved-on"] = 2

        save("a/app")

        // Id 3 is gone from GitHub, id 2 has its name, id 1 has the name of id 2.
        assertEquals(mapOf(1L to "b/renamed", 2L to "c/moved-on", 10L to "a/app"), rows())
    }

    @Test
    fun `two repos that swapped names both keep their rows`() {
        store(1, "a/app")
        store(2, "a/other")
        onGitHub["a/app"] = 2
        onGitHub["a/other"] = 1

        save("a/app")

        assertEquals(mapOf(1L to "a/other", 2L to "a/app"), rows())
    }

    @Test
    fun `nothing changes when GitHub gives no clear answer`() {
        store(1, "a/app")
        onGitHub["a/app"] = 10
        val answers = listOf<() -> HttpStatusCode>(
            { HttpStatusCode.Forbidden },
            { HttpStatusCode.TooManyRequests },
            { HttpStatusCode.InternalServerError },
            { throw IOException("timeout") },
        )

        for (answer in answers) {
            idAnswer = answer
            assertFails { save("a/app") }
            assertEquals(mapOf(1L to "a/app"), rows())
        }
        assertTrue(searchRequests.isEmpty(), "$searchRequests")
    }

    @Test
    fun `an outdated search result does not push out the repo that has the name`() {
        store(10, "a/app")
        onGitHub["a/app"] = 10

        assertFails { runBlocking { client.persist(found(1, "a/app")) } }

        assertEquals(mapOf(10L to "a/app"), rows())
    }

    @Test
    fun `GitHub is asked about an id only on a conflict`() {
        store(1, "a/app")
        onGitHub["a/app"] = 1
        onGitHub["a/new"] = 2

        save("a/app")
        save("a/new")

        assertEquals(mapOf(1L to "a/app", 2L to "a/new"), rows())
        assertTrue(askedIds.isEmpty(), "$askedIds")
    }

    @Test
    fun `a repo that can't be saved does not stop the re-index`() {
        store(1, "a/one")
        store(2, "a/broken")
        store(3, "a/three")
        onGitHub["a/one"] = 1
        onGitHub["a/broken"] = 20
        onGitHub["a/three"] = 3
        idAnswer = { HttpStatusCode.InternalServerError }

        val failed = runBlocking {
            runBackfill(client, platformCandidates(after = null, limit = 10), isQuietWindow = { false })
        }

        assertEquals(listOf("a/broken"), failed)
        assertEquals(mapOf(1L to "a/one", 2L to "a/broken", 3L to "a/three"), rows())
        assertEquals(2L, count("repos WHERE latest_release_tag = 'v1' AND id IN (1, 3)"))
    }

    @Test
    fun `the refresh job moves a repo it can't refresh to the back and goes on`() {
        store(1, "a/recreated")
        store(2, "a/against-law")
        store(3, "a/against-terms")
        store(4, "a/rate-limited")
        store(5, "a/fine")
        sql("UPDATE repos SET indexed_at = NOW() - INTERVAL '10 days' + id * INTERVAL '1 day'")
        onGitHub["a/recreated"] = 10
        val legalReasons = HttpStatusCode(451, "Unavailable For Legal Reasons")
        idAnswer = { legalReasons }
        refusals["a/against-law"] = legalReasons to "Repository access blocked"
        refusals["a/against-terms"] = HttpStatusCode.Forbidden to "Repository access blocked"
        refusals["a/rate-limited"] = HttpStatusCode.Forbidden to "You have exceeded a secondary rate limit"
        onGitHub["a/fine"] = 5

        runBlocking { RepoRefreshWorker(client).processBatch() }

        assertEquals(listOf(1L), askedIds.toList())
        assertEquals("a/recreated", rows()[1])
        assertEquals(1L, count("repos WHERE latest_release_tag = 'v1' AND id = 5"))
        val notMoved = query("SELECT id FROM repos WHERE indexed_at < NOW() - INTERVAL '1 hour'") { it.getLong(1) }
        assertEquals(listOf(4L), notMoved, "a rate limit says nothing about the repo, so it stays first")
    }

    @Test
    fun `the refresh job deletes a repo that is gone and keeps one GitHub still has`() {
        store(1, "a/gone")
        store(2, "a/old-name")
        onGitHub["b/new-name"] = 2

        runBlocking { RepoRefreshWorker(client).processBatch() }

        assertEquals(mapOf(2L to "a/old-name"), rows())
        assertEquals(setOf("DELETE /indexes/repos/documents/1"), searchRequests.filter { it.startsWith("DELETE") }.toSet())
    }

    @Test
    fun `a repo that is gone stays until the search index has deleted it`() {
        store(1, "a/gone")
        searchStatus = 503

        runBlocking { RepoRefreshWorker(client).processBatch() }

        assertEquals(mapOf(1L to "a/gone"), rows())
    }

    @Test
    fun `the re-index continues after a given id`() {
        store(1, "a/one")
        store(2, "a/two")
        store(3, "a/three")
        store(4, "a/nothing-to-install", android = false)

        assertEquals(listOf(1L, 2L, 3L), platformCandidates(after = null, limit = 10).map { it.first })
        assertEquals(listOf(3L to "a/three"), platformCandidates(after = 2, limit = 10))
    }

    private fun save(fullName: String) = runBlocking {
        val result = client.refreshRepo(fullName)
        client.persist((result as GitHubSearchClient.RefreshResult.Ok).repo)
    }

    private fun found(id: Long, fullName: String) = GitHubSearchClient.RepoWithRelease(
        repo = GitHubRepo(
            id = id,
            name = fullName.substringAfter('/'),
            fullName = fullName,
            owner = GitHubOwner(fullName.substringBefore('/')),
            htmlUrl = "https://github.com/$fullName",
        ),
        release = GitHubRelease(tagName = "v1"),
        platformFlags = mapOf("android" to true),
    )

    private fun repoJson(id: Long, fullName: String): String {
        val (owner, name) = fullName.split('/')
        return """{"id":$id,"name":"$name","full_name":"$fullName","owner":{"login":"$owner"},""" +
            """"html_url":"https://github.com/$fullName","stargazers_count":5}"""
    }

    private fun store(id: Long, fullName: String, score: Double = 0.1, android: Boolean = true) {
        val (owner, name) = fullName.split('/')
        sql(
            "INSERT INTO repos (id, full_name, owner, name, html_url, has_installers_android, search_score) " +
                "VALUES ($id, '$fullName', '$owner', '$name', 'https://github.com/$fullName', $android, $score)",
        )
    }

    private fun rows(): Map<Long, String> = query("SELECT id, full_name FROM repos ORDER BY id") {
        it.getLong(1) to it.getString(2)
    }.toMap()

    private fun count(from: String): Long = query("SELECT COUNT(*) FROM $from") { it.getLong(1) }.single()

    private fun sql(statement: String) {
        transaction {
            val conn = TransactionManager.current().connection.connection as java.sql.Connection
            conn.createStatement().use { it.execute(statement) }
        }
    }

    private fun <T> query(statement: String, map: (java.sql.ResultSet) -> T): List<T> = transaction {
        val conn = TransactionManager.current().connection.connection as java.sql.Connection
        conn.createStatement().use { st ->
            st.executeQuery(statement).use { rs -> buildList { while (rs.next()) add(map(rs)) } }
        }
    }

    private companion object {
        // One database for the whole class; Testcontainers' reaper removes it.
        val database: Database? by lazy {
            if (!runCatching { DockerClientFactory.instance().isDockerAvailable }.getOrDefault(false)) return@lazy null
            val container = PostgreSQLContainer("postgres:17-alpine").apply { start() }
            Database.connect(
                url = container.jdbcUrl,
                driver = "org.postgresql.Driver",
                user = container.username,
                password = container.password,
            ).also { DatabaseFactory.runMigrations() }
        }
    }
}
