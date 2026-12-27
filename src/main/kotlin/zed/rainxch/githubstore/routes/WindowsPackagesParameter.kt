package zed.rainxch.githubstore.routes

import io.ktor.server.application.*

// `windows_packages=true` on the list endpoints: the client can save a ZIP or
// MSIX, so repos that offer Windows nothing else count as Windows apps. A query
// parameter and not a header, because the CDN caches per URL.
internal fun ApplicationCall.asksForWindowsPackages(): Boolean =
    request.queryParameters["windows_packages"] == "true"
