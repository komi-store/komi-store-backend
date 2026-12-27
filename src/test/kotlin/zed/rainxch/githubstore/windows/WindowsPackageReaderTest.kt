package zed.rainxch.githubstore.windows

import io.ktor.client.engine.mock.*
import io.ktor.http.*
import kotlinx.coroutines.runBlocking
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class WindowsPackageReaderTest {

    private val zip = zipOf("App.exe" to program(WINDOW))
    private val file = WindowsPackageFile(1, "app.zip", "https://github.com/o/r/releases/download/v1/app.zip", zip.size.toLong())
    private val signedUrl = "https://release-assets.githubusercontent.com/file?sig=abc%2Bdef"

    private fun inspect(file: WindowsPackageFile = this.file, handler: MockRequestHandler) = runBlocking {
        WindowsPackageReader(MockEngine(handler)).inspect(file)
    }

    private fun MockRequestHandleScope.redirect(to: String) =
        respond("", HttpStatusCode.Found, headersOf(HttpHeaders.Location, to))

    @Test
    fun `follows the redirect and reads ranges from the file host`() {
        val requested = mutableListOf<Url>()
        val verdict = inspect { request ->
            requested += request.url
            if (request.url.host == "github.com") return@inspect redirect(signedUrl)
            val (from, to) = request.headers[HttpHeaders.Range]!!.removePrefix("bytes=").split("-").map { it.toInt() }
            respond(zip.copyOfRange(from, to + 1), HttpStatusCode.PartialContent)
        }
        assertEquals(PackageVerdict.APP, verdict)
        assertEquals(1, requested.count { it.host == "github.com" })
        assertTrue(requested.last().toString().endsWith("sig=abc%2Bdef"), "the signature must stay as it was")
    }

    @Test
    fun `never leaves GitHub`() {
        for (target in listOf("http://169.254.169.254/latest", "https://evil.example/a.zip", "https://githubusercontent.com.evil.example/")) {
            assertFailsWith<IOException> { inspect { redirect(target) } }
        }
        assertFailsWith<IOException> { inspect(file.copy(url = "http://localhost:7700/keys")) { respond("") } }
    }

    @Test
    fun `refuses a host that sends the whole file`() {
        assertFailsWith<IOException> {
            inspect { if (it.url.host == "github.com") redirect(signedUrl) else respond(zip, HttpStatusCode.OK) }
        }
    }

    // Editing a release's tag moves the URL but keeps the asset id.
    @Test
    fun `a missing file is not a verdict`() {
        assertFailsWith<IOException> { inspect { respond("", HttpStatusCode.NotFound) } }
    }
}
