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

class ReleaseListTest {

    // What GitHub answers for a release list, by page size.
    private fun refresh(answers: Map<String, Pair<HttpStatusCode, String>>) = runBlocking {
        GitHubSearchClient(
            MeilisearchClient(url = "http://127.0.0.1:1", apiKey = "test"),
            WindowsPackages(),
            engine = MockEngine { request ->
                val (status, body) = if (request.url.encodedPath.endsWith("/releases")) {
                    answers.getValue(request.url.parameters["per_page"]!!)
                } else {
                    HttpStatusCode.OK to
                        """{"id":1,"name":"app","full_name":"o/app","owner":{"login":"o"},"html_url":"https://github.com/o/app"}"""
                }
                respond(body, status, headersOf(HttpHeaders.ContentType, "application/json"))
            },
        ).refreshRepo("o/app")
    }

    private val timeout = HttpStatusCode.GatewayTimeout to """{"message":"timeout"}"""
    private val oneRelease = HttpStatusCode.OK to """[{"tag_name":"v1","assets":[{"name":"app.exe"}]}]"""

    @Test
    fun `a list that is too big for GitHub is asked for in smaller pages`() {
        val result = refresh(mapOf("100" to timeout, "30" to oneRelease))

        assertEquals("v1", assertIs<GitHubSearchClient.RefreshResult.Ok>(result).repo.release.tagName)
    }

    @Test
    fun `a list GitHub doesn't answer is not taken for a repo without releases`() {
        assertEquals(GitHubSearchClient.RefreshResult.TransientFailure, refresh(mapOf("100" to timeout, "30" to timeout)))
    }

    @Test
    fun `an empty list is a repo without releases`() {
        assertIs<GitHubSearchClient.RefreshResult.NoUsableRelease>(refresh(mapOf("100" to (HttpStatusCode.OK to "[]"))))
    }
}
