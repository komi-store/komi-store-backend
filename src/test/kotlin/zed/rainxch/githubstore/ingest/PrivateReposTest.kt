package zed.rainxch.githubstore.ingest

import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.runBlocking
import zed.rainxch.githubstore.db.MeilisearchClient
import zed.rainxch.githubstore.windows.WindowsPackages
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

// A signed-in user's token also finds that user's private repos. None of them may
// reach the catalogue, which everyone can read.
class PrivateReposTest {

    private val privateRepo =
        """{"id":1,"name":"app","full_name":"o/app","owner":{"login":"o"},""" +
            """"html_url":"https://github.com/o/app","stargazers_count":50,"private":true}"""

    private val asked = mutableListOf<String>()

    private val client = GitHubSearchClient(
        MeilisearchClient(url = "http://127.0.0.1:1", apiKey = "test"),
        WindowsPackages(),
        engine = MockEngine { request ->
            val path = request.url.encodedPath
            asked += path
            val body = when {
                path.startsWith("/search/") -> """{"total_count":1,"items":[$privateRepo]}"""
                path.endsWith("/releases") -> """[{"tag_name":"v1","assets":[{"name":"app.apk"}]}]"""
                else -> privateRepo
            }
            respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
        },
    )

    @Test
    fun `the live search leaves out a private repo`() = runBlocking {
        val found = client.explore("app", platform = null, page = 1, userToken = "user")

        assertTrue(found.items.isEmpty(), "${found.items}")
        assertEquals(listOf("/search/repositories"), asked.distinct())
    }

    @Test
    fun `a refresh shows a private repo to its user without a result to save`() = runBlocking {
        assertIs<GitHubSearchClient.RefreshResult.NoUsableRelease>(client.refreshRepo("o/app", userToken = "user"))
        assertEquals(listOf("/repos/o/app"), asked)
    }

    @Test
    fun `a refresh with the server's own token treats a private repo as gone`() = runBlocking {
        assertEquals(GitHubSearchClient.RefreshResult.Gone, client.refreshRepo("o/app"))
    }
}
