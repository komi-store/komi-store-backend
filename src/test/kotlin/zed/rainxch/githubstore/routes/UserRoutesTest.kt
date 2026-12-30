package zed.rainxch.githubstore.routes

import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import zed.rainxch.githubstore.db.ResourceCacheRepository
import zed.rainxch.githubstore.ingest.GitHubResourceClient
import kotlin.test.Test
import kotlin.test.assertEquals

class UserRoutesTest {

    private class NoCache : ResourceCacheRepository() {
        override suspend fun get(key: String): CacheEntry? = null

        override suspend fun put(
            key: String,
            body: String,
            etag: String?,
            status: Int,
            contentType: String,
            ttlSeconds: Long,
        ) = Unit
    }

    // GitHub shows users more of their own profile and stars than everyone may see.
    @Test
    fun `profiles and stars are fetched without the caller's token`() = testApplication {
        val sentTokens = mutableListOf<String?>()
        val gitHub = MockEngine { request ->
            sentTokens += request.headers[HttpHeaders.Authorization]
            respond("{}", HttpStatusCode.OK)
        }
        val resources = GitHubResourceClient(NoCache(), fallbackTokenProvider = { "server" }, engine = gitHub)
        application {
            routing {
                userRoutes(resources)
                userStarredRoutes(resources)
            }
        }

        for (path in listOf("/user/someone", "/users/someone/starred")) {
            val response = client.get(path) { header("X-GitHub-Token", "caller") }
            assertEquals(HttpStatusCode.OK, response.status)
        }
        assertEquals(listOf<String?>("token server", "token server"), sentTokens)
    }
}
