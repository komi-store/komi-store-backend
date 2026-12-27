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
// Windows support like any installer; command-line tools only where people
// search for something by name. Everyone else, v1.9.4 and older included, cannot
// save a ZIP, so repos that are only listed because of one are left out.
fun List<RepoResponse>.forCaller(
    platform: String?,
    windowsPackages: Boolean,
    commandLineTools: Boolean = false,
): List<RepoResponse> = mapNotNull { repo ->
    val isPackageWanted =
        windowsPackages && (commandLineTools || repo.windowsPackage?.kind != WindowsPackage.KIND_CLI)
    when {
        isPackageWanted -> repo.countingWindowsPackage()
        repo.isListedForPackage(platform) -> null
        else -> repo
    }
}

// True when nothing but a ZIP or MSIX puts this repo in a list for `platform`.
fun RepoResponse.isListedForPackage(platform: String?): Boolean =
    windowsPackage != null && !hasInstallersWindows &&
        (platform == "windows" || !(hasInstallersAndroid || hasInstallersMacos || hasInstallersLinux))

private fun RepoResponse.countingWindowsPackage(): RepoResponse {
    if (windowsPackage == null || hasInstallersWindows) return this
    val release = PlatformRelease(windowsPackage.tag, windowsPackage.publishedAt)
    return copy(
        hasInstallersWindows = true,
        platformReleases = platformReleases.orEmpty() + ("windows" to release),
    )
}
