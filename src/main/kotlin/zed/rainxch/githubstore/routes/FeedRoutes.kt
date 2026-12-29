package zed.rainxch.githubstore.routes

import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlinx.serialization.json.Json
import zed.rainxch.githubstore.feed.FeedCandidateService
import zed.rainxch.githubstore.feed.FeedService
import zed.rainxch.githubstore.model.FeedCandidatesResponse
import zed.rainxch.githubstore.model.FeedResponse
import zed.rainxch.githubstore.model.FeedTopicsResponse
import zed.rainxch.githubstore.reviews.RepoRatings

private val VALID_FEED_PLATFORMS = setOf("android", "windows", "macos", "linux")
private const val MAX_PAGE = 25

// Anonymous discovery feed (feed brief v1). No auth, no X-GitHub-Token, no
// per-user state — the response is identical for every caller on the same
// (platform, page, day), which is what makes the long shared edge cache
// correct. Client-side personalization happens on-device against this
// shared candidate stream; the server never learns who is reading.
fun Route.feedRoutes(feedService: FeedService, repoRatings: RepoRatings) {
    get("/feed") {
        val platform = call.request.queryParameters["platform"]
        if (!platform.isFeedPlatform()) return@get call.respondInvalidPlatform()

        val page = (call.request.queryParameters["page"]?.toIntOrNull() ?: 1).coerceIn(1, MAX_PAGE)
        val limit = (call.request.queryParameters["limit"]?.toIntOrNull() ?: 20).coerceIn(1, 50)

        val result = feedService.page(platform, page, limit, windowsPackages = call.asksForWindowsPackages())

        // max-age 900 serves browsers/proxies; the app ignores it (no
        // HttpCache plugin client-side) and keys its own CacheManager on the
        // rotation tag. s-maxage 3600 lets the CDN absorb the whole day's
        // traffic on ~25 pages × 5 platform variants.
        call.response.header(HttpHeaders.CacheControl, "public, max-age=900, s-maxage=3600")
        call.respond(
            FeedResponse(
                // Attached after FeedService's daily cache, so ratings stay current.
                items = repoRatings.attach(result.items),
                page = result.page,
                hasMore = result.hasMore,
                generatedAt = result.generatedAt,
                rotation = result.rotation,
            ),
        )
    }
}

// What the app needs to rank For You on the device (docs/backend/feed-endpoint.md).
// Anonymous like /feed: a caller gets the whole list, so nothing here can say
// which apps they have or like.
fun Route.feedCandidateRoutes(candidates: FeedCandidateService, repoRatings: RepoRatings) {
    get("/feed/candidates") {
        val platform = call.request.queryParameters["platform"]
        if (!platform.isFeedPlatform()) return@get call.respondInvalidPlatform()

        val daily = candidates.daily(platform, windowsPackages = call.asksForWindowsPackages())
        val rated = repoRatings.attach(daily.items.map { it.repo })
        call.response.header(HttpHeaders.CacheControl, "public, max-age=900, s-maxage=3600")
        call.respondCompact(
            FeedCandidatesResponse(
                items = daily.items.zip(rated) { candidate, repo -> candidate.copy(repo = repo) },
                generatedAt = daily.generatedAt,
                rotation = daily.rotation,
            ),
        )
    }

    get("/feed/topics") {
        val platform = call.request.queryParameters["platform"]
        if (!platform.isFeedPlatform()) return@get call.respondInvalidPlatform()

        val daily = candidates.daily(platform, windowsPackages = call.asksForWindowsPackages())
        // Topics hardly change from one day to the next.
        call.response.header(HttpHeaders.CacheControl, "public, max-age=3600, s-maxage=86400")
        call.respondCompact(FeedTopicsResponse(daily.topics, daily.generatedAt))
    }
}

private fun String?.isFeedPlatform() = this == null || this in VALID_FEED_PLATFORMS

private suspend fun ApplicationCall.respondInvalidPlatform() = respond(
    HttpStatusCode.BadRequest,
    mapOf("error" to "Invalid platform. Must be one of: $VALID_FEED_PLATFORMS"),
)

// Leaves out nulls and defaults: over 1,500 repos they are a third of the bytes.
private val compactJson = Json {
    encodeDefaults = false
    explicitNulls = false
}

private suspend inline fun <reified T> ApplicationCall.respondCompact(body: T) =
    respondText(compactJson.encodeToString(body), ContentType.Application.Json)
