package zed.rainxch.githubstore.windows

import io.ktor.client.*
import io.ktor.client.engine.*
import io.ktor.client.engine.cio.*
import io.ktor.client.plugins.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.utils.io.*
import kotlinx.io.readByteArray
import java.io.IOException

// Opens a GitHub release file over HTTP range requests, a few KB at a time.
class WindowsPackageReader(
    // Tests pass a MockEngine; production uses CIO.
    private val engine: HttpClientEngine? = null,
) {
    private val http: HttpClient by lazy {
        HttpClient(engine ?: CIO.create()) {
            install(HttpTimeout) {
                requestTimeoutMillis = 10_000
                connectTimeoutMillis = 5_000
                socketTimeoutMillis = 10_000
            }
            followRedirects = false
            expectSuccess = false
        }
    }

    suspend fun inspect(file: WindowsPackageFile): PackageVerdict {
        val location = resolve(file.url)
        return WindowsPackageInspector.inspect(file.name, file.size) { offset, length ->
            readRange(location, offset, length)
        }
    }

    // github.com answers an asset URL with a redirect to a signed URL on the
    // file host (after another one when the repo was renamed). Resolved once so
    // the ranges don't each go through github.com. A missing file is a failed
    // read and not a verdict: editing a release's tag moves the URL but keeps
    // the asset id.
    private suspend fun resolve(url: String): Url {
        var current = Url(url)
        repeat(MAX_REDIRECTS) {
            if (current.protocol != URLProtocol.HTTPS) throw IOException("Not an https URL")
            if (current.host.endsWith(FILE_HOST_SUFFIX)) return current
            // URLs come from the database and from redirects: never let one
            // point this server anywhere else.
            if (current.host != "github.com") throw IOException("Unexpected host ${current.host}")

            val response = http.head(current)
            when (response.status.value) {
                in 300..399 -> current = Url(
                    response.headers[HttpHeaders.Location] ?: throw IOException("Redirect without a location")
                )
                else -> throw IOException("Asset URL answered ${response.status}")
            }
        }
        throw IOException("Too many redirects")
    }

    private suspend fun readRange(location: Url, offset: Long, length: Int): ByteArray =
        http.prepareGet(location) {
            header(HttpHeaders.Range, "bytes=$offset-${offset + length - 1}")
        }.execute { response ->
            // A host that ignores the range would send the whole file.
            if (response.status != HttpStatusCode.PartialContent) {
                throw IOException("Range request answered ${response.status}")
            }
            val bytes = response.bodyAsChannel().readRemaining(length.toLong()).readByteArray()
            if (bytes.size != length) throw IOException("Expected $length bytes, got ${bytes.size}")
            bytes
        }

    private companion object {
        const val MAX_REDIRECTS = 4
        const val FILE_HOST_SUFFIX = ".githubusercontent.com"
    }
}
