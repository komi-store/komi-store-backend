package zed.rainxch.githubstore

import io.ktor.client.request.*
import io.ktor.http.*
import io.ktor.server.plugins.ratelimit.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.server.testing.*
import kotlin.test.Test
import kotlin.test.assertEquals

// Runs against the real limits from configureHTTP. The other route tests
// register their own unlimited buckets, so they cannot notice a limit that
// locks users out.
class SignInRateLimitTest {

    private val workerIp = "2001:db8::1"

    @Test
    fun `a hundred browser sign-ins a minute through the one worker address are accepted`() = testApplication {
        setupApp()

        repeat(100) {
            assertEquals(HttpStatusCode.OK, signIn("oauth-state", workerIp))
            assertEquals(HttpStatusCode.OK, signIn("oauth-exchange", workerIp))
        }
    }

    @Test
    fun `browser sign-ins still have a ceiling if the shared secret leaks`() = testApplication {
        setupApp()

        repeat(120) { assertEquals(HttpStatusCode.OK, signIn("oauth-state", workerIp)) }
        assertEquals(HttpStatusCode.TooManyRequests, signIn("oauth-state", workerIp))
    }

    @Test
    fun `a failed code can be retried and one address does not block another`() = testApplication {
        setupApp()

        repeat(5) { assertEquals(HttpStatusCode.OK, signIn("auth-start", "192.0.2.1")) }
        assertEquals(HttpStatusCode.TooManyRequests, signIn("auth-start", "192.0.2.1"))
        assertEquals(HttpStatusCode.OK, signIn("auth-start", "192.0.2.2"))
    }

    private fun ApplicationTestBuilder.setupApp() = application {
        configureSerialization()
        configureHTTP()
        routing {
            for (bucket in listOf("oauth-state", "oauth-exchange", "auth-start")) {
                rateLimit(RateLimitName(bucket)) {
                    post("/$bucket") { call.respondText("ok") }
                }
            }
        }
    }

    private suspend fun ApplicationTestBuilder.signIn(bucket: String, ip: String): HttpStatusCode =
        client.post("/$bucket") { header("CF-Connecting-IP", ip) }.status
}
