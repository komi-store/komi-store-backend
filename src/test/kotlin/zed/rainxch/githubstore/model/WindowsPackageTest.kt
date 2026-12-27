package zed.rainxch.githubstore.model

import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class WindowsPackageTest {

    private val json = Json { encodeDefaults = true }

    private fun repo(name: String, windows: Boolean = false, macos: Boolean = false, pkg: String? = null) = RepoResponse(
        id = 1,
        name = name,
        fullName = "o/$name",
        owner = RepoOwner(login = "o", avatarUrl = null),
        description = null,
        defaultBranch = null,
        htmlUrl = "https://github.com/o/$name",
        stargazersCount = 0,
        forksCount = 0,
        openIssuesCount = 0,
        language = null,
        topics = emptyList(),
        releasesUrl = "",
        updatedAt = null,
        createdAt = null,
        hasInstallersWindows = windows,
        hasInstallersMacos = macos,
        platformReleases = if (macos) mapOf("macos" to PlatformRelease("v2", null)) else null,
        windowsPackage = pkg?.let { WindowsPackage(it, "v1", "2026-09-01T00:00:00Z") },
    )

    private val exe = repo("exe", windows = true)
    private val zipOnly = repo("zip", pkg = "app")
    private val zipAndMac = repo("mixed", macos = true, pkg = "app")
    private val all = listOf(exe, zipOnly, zipAndMac)

    @Test
    fun `callers that ask see a package as Windows support`() {
        val seen = all.forCaller(platform = "windows", windowsPackages = true)
        assertEquals(listOf(true, true, true), seen.map { it.hasInstallersWindows })
        assertEquals("v1", seen[1].platformReleases?.get("windows")?.tag)
        assertEquals(setOf("macos", "windows"), seen[2].platformReleases?.keys)
    }

    @Test
    fun `command-line tools only count where people search`() {
        val tool = repo("tool", pkg = "cli")
        val toolAndMac = repo("mixed-tool", macos = true, pkg = "cli")
        val tools = listOf(tool, toolAndMac)
        assertEquals(emptyList(), tools.forCaller(platform = "windows", windowsPackages = true))
        assertEquals(listOf(toolAndMac), tools.forCaller(platform = null, windowsPackages = true))
        val searched = tools.forCaller(platform = "windows", windowsPackages = true, commandLineTools = true)
        assertEquals(listOf(true, true), searched.map { it.hasInstallersWindows })
        assertEquals(emptyList(), tools.forCaller(platform = "windows", windowsPackages = false, commandLineTools = true))
    }

    @Test
    fun `other callers see what they saw before`() {
        assertEquals(listOf(exe), all.forCaller(platform = "windows", windowsPackages = false))
        assertEquals(listOf(exe, zipAndMac), all.forCaller(platform = null, windowsPackages = false))
        assertEquals(listOf(zipAndMac), listOf(zipAndMac).forCaller(platform = "macos", windowsPackages = false))
    }

    @Test
    fun `the package itself is never sent`() {
        val body = json.encodeToString(RepoResponse.serializer(), zipOnly)
        assertFalse("windowsPackage" in body, body)
    }
}
