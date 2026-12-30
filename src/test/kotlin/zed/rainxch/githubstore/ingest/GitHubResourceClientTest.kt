package zed.rainxch.githubstore.ingest

import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.runBlocking
import zed.rainxch.githubstore.db.ResourceCacheRepository
import zed.rainxch.githubstore.db.ResourceCacheRepository.CacheEntry
import java.time.OffsetDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class GitHubResourceClientTest {

    private class InMemoryCache : ResourceCacheRepository() {
        val entries = mutableMapOf<String, CacheEntry>()

        override suspend fun get(key: String): CacheEntry? = entries[key]

        override suspend fun put(
            key: String,
            body: String,
            etag: String?,
            status: Int,
            contentType: String,
            ttlSeconds: Long,
        ) {
            val now = OffsetDateTime.now()
            entries[key] = CacheEntry(key, body, etag, status, contentType, now, now.plusSeconds(ttlSeconds))
        }

        override suspend fun refreshTtl(key: String, ttlSeconds: Long) {
            entries[key] = entries.getValue(key).copy(expiresAt = OffsetDateTime.now().plusSeconds(ttlSeconds))
        }
    }

    private val key = "releases:ente/ente?page=1&per_page=50"
    private val url = "https://api.github.com/repos/ente/ente/releases?per_page=50&page=1"

    private fun client(cache: InMemoryCache, status: HttpStatusCode, vararg headers: Pair<String, String>) =
        GitHubResourceClient(
            cacheRepository = cache,
            isQuietWindow = { true },
            engine = MockEngine {
                respond("""{"message":"API rate limit exceeded"}""", status, headersOf(*headers.map { it.first to listOf(it.second) }.toTypedArray()))
            },
        )

    private fun staleGoodEntry(): CacheEntry {
        val then = OffsetDateTime.now().minusHours(2)
        return CacheEntry("$key|anon", """[{"tag_name":"auth-v4.4.25"}]""", null, 200, "application/json", then, then.plusHours(1))
    }

    @Test
    fun `rate limit serves the last good copy and keeps it cached`() = runBlocking {
        val cache = InMemoryCache().apply { entries["$key|anon"] = staleGoodEntry() }
        val result = client(cache, HttpStatusCode.Forbidden, "x-ratelimit-remaining" to "0")
            .fetchCached(cacheKey = key, upstreamUrl = url, userToken = null, ttlSeconds = 3600)

        val stale = assertIs<GitHubResourceClient.Result.StaleFallback>(result)
        assertEquals("""[{"tag_name":"auth-v4.4.25"}]""", stale.body)
        assertEquals(200, cache.entries.getValue("$key|anon").status)
    }

    @Test
    fun `rate limit without a cached copy is an upstream error, not a cached 403`() = runBlocking {
        val cache = InMemoryCache()
        val result = client(cache, HttpStatusCode.TooManyRequests, "retry-after" to "60")
            .fetchCached(cacheKey = key, upstreamUrl = url, userToken = null, ttlSeconds = 3600)

        assertIs<GitHubResourceClient.Result.UpstreamError>(result)
        assertEquals(emptyMap(), cache.entries)
    }

    @Test
    fun `a plain 403 is still cached as a negative answer`() = runBlocking {
        val cache = InMemoryCache()
        val result = client(cache, HttpStatusCode.Forbidden)
            .fetchCached(cacheKey = key, upstreamUrl = url, userToken = null, ttlSeconds = 3600)

        assertEquals(403, assertIs<GitHubResourceClient.Result.NegativeHit>(result).status)
        assertEquals(403, cache.entries.getValue("$key|anon").status)
    }

    // What GitHub was asked for, and an answer per path, or a 304 when the request
    // has an ETag. `scopes` is what it says about the token, which a 304 leaves out.
    private val asked = mutableListOf<String>()

    private fun gitHub(cache: InMemoryCache, scopes: String?, vararg answers: Pair<String, String>) =
        GitHubResourceClient(
            cacheRepository = cache,
            engine = MockEngine { request ->
                val path = request.url.encodedPath
                asked += path
                if (request.headers.contains(HttpHeaders.IfNoneMatch)) {
                    return@MockEngine respond("", HttpStatusCode.NotModified)
                }
                val headers = if (scopes == null) headersOf() else headersOf("X-OAuth-Scopes", scopes)
                respond(answers.toMap().getValue(path), HttpStatusCode.OK, headers)
            },
        )

    private fun GitHubResourceClient.get(key: String, path: String, userToken: String? = "user") = runBlocking {
        fetchCached(cacheKey = key, upstreamUrl = "https://api.github.com$path", userToken = userToken, ttlSeconds = 3600)
    }

    private val publicRepo = "/repos/o/app" to """{"id":1,"private":false}"""
    private val privateRepo = "/repos/o/app" to """{"id":1, "private": true}"""
    private val releases = "/repos/o/app/releases" to """[{"tag_name":"v1","draft":false}]"""

    @Test
    fun `a private repo is not stored or handed on`() {
        for (scopes in listOf("repo", "public_repo", null)) {
            val cache = InMemoryCache()
            val result = gitHub(cache, scopes, privateRepo).get("repo:o/app", "/repos/o/app")

            assertIs<GitHubResourceClient.Result.UpstreamError>(result)
            assertEquals(emptyMap(), cache.entries)
        }
    }

    @Test
    fun `the releases of a private repo are not stored or handed on`() {
        for (scopes in listOf("read:user, repo", "", null)) {
            val cache = InMemoryCache()
            val result = gitHub(cache, scopes, privateRepo, releases).get("releases:o/app", "/repos/o/app/releases")

            assertIs<GitHubResourceClient.Result.UpstreamError>(result)
            assertEquals(emptyMap(), cache.entries)
        }
    }

    @Test
    fun `the releases of a repo that turned private are not kept alive`() {
        val cache = InMemoryCache().apply { entries["releases:o/app|signed-in"] = expiredReleases("signed-in") }

        val result = gitHub(cache, "repo", privateRepo).get("releases:o/app", "/repos/o/app/releases")

        assertIs<GitHubResourceClient.Result.UpstreamError>(result)
        assertEquals(false, cache.entries.getValue("releases:o/app|signed-in").isFresh())
    }

    @Test
    fun `unchanged releases of a public repo are served and kept`() {
        val cache = InMemoryCache().apply { entries["releases:o/app|signed-in"] = expiredReleases("signed-in") }

        val result = gitHub(cache, "repo", publicRepo).get("releases:o/app", "/repos/o/app/releases")

        assertEquals(releases.second, assertIs<GitHubResourceClient.Result.Hit>(result).body)
        assertEquals(true, cache.entries.getValue("releases:o/app|signed-in").isFresh())
    }

    @Test
    fun `without a user's token unchanged releases need no extra request`() {
        val cache = InMemoryCache().apply { entries["releases:o/app|anon"] = expiredReleases("anon") }

        val result = gitHub(cache, "public_repo").get("releases:o/app", "/repos/o/app/releases", userToken = null)

        assertIs<GitHubResourceClient.Result.Hit>(result)
        assertEquals(listOf("/repos/o/app/releases"), asked)
    }

    private fun expiredReleases(slot: String): CacheEntry {
        val then = OffsetDateTime.now().minusHours(2)
        return CacheEntry("releases:o/app|$slot", releases.second, "etag", 200, "application/json", then, then.plusHours(1))
    }

    @Test
    fun `a repo that only its users can see is not taken for a public one`() {
        val now = OffsetDateTime.now()
        val notFound = CacheEntry("public:o/app|signed-in", "", null, 404, "application/json", now, now.plusMinutes(15))
        val cache = InMemoryCache().apply { entries[notFound.key] = notFound }

        val result = gitHub(cache, "repo", releases).get("releases:o/app", "/repos/o/app/releases")

        assertIs<GitHubResourceClient.Result.UpstreamError>(result)
        assertEquals(setOf(notFound.key), cache.entries.keys)
    }

    @Test
    fun `drafts are taken out of a release list`() {
        val drafts = "/repos/o/app/releases" to
            """[{"tag_name":"v2","draft": true,"body":"\"draft\":true"},{"tag_name":"v1","draft":false,"body":"\"draft\":true"}]"""
        for (userToken in listOf("user", null)) {
            val cache = InMemoryCache()
            val result = gitHub(cache, "public_repo", drafts).get("releases:o/app", "/repos/o/app/releases", userToken)

            val published = """[{"tag_name":"v1","draft":false,"body":"\"draft\":true"}]"""
            assertEquals(published, assertIs<GitHubResourceClient.Result.Hit>(result).body)
            assertEquals(published, cache.entries.values.single().body)
        }
    }

    @Test
    fun `a public repo is asked about once and its answers are stored`() {
        val cache = InMemoryCache()
        val readme = "/repos/o/app/readme" to """{"content":"aGk="}"""
        val client = gitHub(cache, "repo", publicRepo, releases, readme)

        assertIs<GitHubResourceClient.Result.Hit>(client.get("releases:o/app", "/repos/o/app/releases"))
        assertIs<GitHubResourceClient.Result.Hit>(client.get("readme:o/app", "/repos/o/app/readme"))
        assertIs<GitHubResourceClient.Result.Hit>(client.get("releases:o/app", "/repos/o/app/releases"))

        assertEquals(listOf("/repos/o/app/releases", "/repos/o/app", "/repos/o/app/readme"), asked)
        assertEquals(setOf("releases:o/app|signed-in", "public:o/app|signed-in", "readme:o/app|signed-in"), cache.entries.keys)
    }

    @Test
    fun `a token that reads public repos only needs no extra request`() {
        val cache = InMemoryCache()
        val result = gitHub(cache, "public_repo, read:user", releases).get("releases:o/app", "/repos/o/app/releases")

        assertIs<GitHubResourceClient.Result.Hit>(result)
        assertEquals(listOf("/repos/o/app/releases"), asked)
    }

    @Test
    fun `an entry from before the check is not read`() {
        val now = OffsetDateTime.now()
        val old = CacheEntry("repo:o/app|authed", privateRepo.second, null, 200, "application/json", now, now.plusDays(1))
        val cache = InMemoryCache().apply { entries[old.key] = old }

        val result = gitHub(cache, "repo", publicRepo).get("repo:o/app", "/repos/o/app")

        assertEquals(publicRepo.second, assertIs<GitHubResourceClient.Result.Hit>(result).body)
    }
}
