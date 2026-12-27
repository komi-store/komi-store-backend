package zed.rainxch.githubstore.routes

import io.ktor.http.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import zed.rainxch.githubstore.ingest.GitHubRelease
import zed.rainxch.githubstore.ingest.GitHubResourceClient
import zed.rainxch.githubstore.match.ForgejoResourceClient
import zed.rainxch.githubstore.model.WindowsPackage
import zed.rainxch.githubstore.util.GitHubIdentifiers
import zed.rainxch.githubstore.windows.WindowsPackages

// What clients ask for when they only need to know what a repo ships, so the
// two routes below share a cache entry.
private const val RELEASES_PER_CHECK = 5

@Serializable
data class WindowsPackageResponse(
    // False while the server is still opening the files; ask again later.
    val checked: Boolean,
    val windowsPackage: WindowsPackage? = null,
    // The files of that release that hold the program, not its symbols or SDK.
    val files: List<String> = emptyList(),
)

fun Route.releasesRoutes(
    resourceClient: GitHubResourceClient,
    forgejoResourceClient: ForgejoResourceClient,
    windowsPackages: WindowsPackages,
) {
    val lenientJson = Json { ignoreUnknownKeys = true }

    // For a GitHub repo that is not in the catalog: does one of its newest
    // releases hold a Windows program in a ZIP or MSIX?
    get("/releases/{owner}/{name}/windows-package") {
        val owner = GitHubIdentifiers.validOwner(call.parameters["owner"])
            ?: return@get call.respond(HttpStatusCode.BadRequest, mapOf("error" to "invalid_owner"))
        val name = GitHubIdentifiers.validName(call.parameters["name"])
            ?: return@get call.respond(HttpStatusCode.BadRequest, mapOf("error" to "invalid_name"))

        val result = resourceClient.fetchCached(
            cacheKey = "releases:$owner/$name?page=1&per_page=$RELEASES_PER_CHECK",
            upstreamUrl = "https://api.github.com/repos/$owner/$name/releases?per_page=$RELEASES_PER_CHECK&page=1",
            userToken = call.request.headers["X-GitHub-Token"]?.takeIf { it.isNotBlank() },
            ttlSeconds = 3600L,
        )
        val body = when (result) {
            is GitHubResourceClient.Result.Hit -> result.body
            is GitHubResourceClient.Result.StaleFallback -> result.body
            is GitHubResourceClient.Result.NegativeHit -> return@get call.respond(
                HttpStatusCode.fromValue(result.status), mapOf("error" to "upstream_${result.status}"),
            )
            is GitHubResourceClient.Result.UpstreamError ->
                return@get call.respond(HttpStatusCode.BadGateway, mapOf("error" to "github_unreachable"))
        }

        val lookup = windowsPackages.find(lenientJson.decodeFromString<List<GitHubRelease>>(body), check = true)
        call.response.header(
            HttpHeaders.CacheControl,
            if (lookup.isComplete) "public, max-age=30, s-maxage=60" else "no-store",
        )
        call.respond(WindowsPackageResponse(lookup.isComplete, lookup.found, lookup.files))
    }

    get("/releases/{owner}/{name}") {
        val owner = GitHubIdentifiers.validOwner(call.parameters["owner"])
            ?: return@get call.respond(HttpStatusCode.BadRequest, mapOf("error" to "invalid_owner"))
        val name = GitHubIdentifiers.validName(call.parameters["name"])
            ?: return@get call.respond(HttpStatusCode.BadRequest, mapOf("error" to "invalid_name"))

        // Allow client to ask for a specific page — cache key includes it so
        // page 1 and page 2 don't collide in the cache.
        val page = (call.request.queryParameters["page"]?.toIntOrNull() ?: 1).coerceIn(1, 50)
        val perPage = (call.request.queryParameters["per_page"]?.toIntOrNull() ?: 100).coerceIn(1, 100)

        // Forge-keyed releases (3.4). Same allowlist + host-keyed cache as
        // /v1/repo. Returns CRLF-normalised upstream JSON; field-shape
        // translation stays on the client until the unified release DTO ships.
        val forgeHost = call.request.queryParameters["host"]?.trim()?.lowercase()
        if (!forgeHost.isNullOrBlank()) {
            if (!forgejoResourceClient.isTrusted(forgeHost)) {
                return@get call.respond(
                    HttpStatusCode.BadRequest,
                    mapOf("error" to "invalid_host", "message" to "host not in trusted forge allowlist"),
                )
            }
            val raw = forgejoResourceClient.fetchReleasesRaw(forgeHost, owner, name, page, perPage)
            if (raw == null) {
                return@get call.respond(HttpStatusCode.BadGateway, mapOf("error" to "forge_unreachable"))
            }
            call.response.header(HttpHeaders.CacheControl, "public, max-age=30, s-maxage=60")
            return@get call.respondText(raw, ContentType.Application.Json, HttpStatusCode.OK)
        }

        val userToken = call.request.headers["X-GitHub-Token"]?.takeIf { it.isNotBlank() }

        val cacheKey = "releases:$owner/$name?page=$page&per_page=$perPage"
        val upstreamUrl =
            "https://api.github.com/repos/$owner/$name/releases?per_page=$perPage&page=$page"

        val ttlSeconds = 3600L // 1 hour — releases publish frequently on active repos

        val result = resourceClient.fetchCached(
            cacheKey = cacheKey,
            upstreamUrl = upstreamUrl,
            userToken = userToken,
            ttlSeconds = ttlSeconds,
        )

        when (result) {
            is GitHubResourceClient.Result.Hit -> {
                // Edge-cache 60s; client already TTLs 6h locally so repeat
                // asks within an hour just hit Gcore.
                call.response.header(HttpHeaders.CacheControl, "public, max-age=30, s-maxage=60")
                call.respondText(result.body, ContentType.parse(result.contentType), HttpStatusCode.OK)
            }
            is GitHubResourceClient.Result.StaleFallback -> {
                // Serving stale because upstream is unreachable right now.
                // Tell intermediaries not to re-cache the stale answer.
                call.response.header(HttpHeaders.CacheControl, "no-store")
                call.response.header("X-Cache-State", "stale-fallback")
                call.respondText(result.body, ContentType.parse(result.contentType), HttpStatusCode.OK)
            }
            is GitHubResourceClient.Result.NegativeHit -> {
                call.response.header(HttpHeaders.CacheControl, "public, max-age=60, s-maxage=300")
                call.respond(HttpStatusCode.fromValue(result.status), mapOf("error" to "upstream_${result.status}"))
            }
            is GitHubResourceClient.Result.UpstreamError -> {
                call.respond(HttpStatusCode.BadGateway, mapOf("error" to "github_unreachable"))
            }
        }
    }
}
