package zed.rainxch.githubstore.model

import kotlinx.serialization.Serializable

// The newest release of a repo without an .exe/.msi whose ZIP or MSIX was
// opened and holds a Windows program. Same JSON shape in repos.windows_package
// and in the Meili doc.
@Serializable
data class WindowsPackage(
    // KIND_APP (has a window) or KIND_CLI (command line).
    val kind: String,
    val tag: String? = null,
    val publishedAt: String? = null,
) {
    companion object {
        const val KIND_APP = "app"
        const val KIND_CLI = "cli"
    }
}

// What one caller may see. Clients that ask for Windows packages get them as
// Windows support like any installer. Everyone else, v1.9.4 and older included,
// cannot save a ZIP, so repos that offer Windows nothing else are left out.
fun List<RepoResponse>.forCaller(platform: String?, windowsPackages: Boolean): List<RepoResponse> = when {
    windowsPackages -> map { it.countingWindowsPackage() }
    platform == "windows" -> filter { it.hasInstallersWindows }
    else -> filterNot { it.shipsOnlyWindowsPackage() }
}

private fun RepoResponse.countingWindowsPackage(): RepoResponse {
    if (windowsPackage == null || hasInstallersWindows) return this
    val release = PlatformRelease(windowsPackage.tag, windowsPackage.publishedAt)
    return copy(
        hasInstallersWindows = true,
        platformReleases = platformReleases.orEmpty() + ("windows" to release),
    )
}

private fun RepoResponse.shipsOnlyWindowsPackage(): Boolean =
    windowsPackage != null &&
        !hasInstallersAndroid && !hasInstallersWindows && !hasInstallersMacos && !hasInstallersLinux
