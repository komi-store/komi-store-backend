package zed.rainxch.githubstore.db

import kotlinx.serialization.json.Json
import zed.rainxch.githubstore.model.WindowsPackage

// repos.windows_package is TEXT holding WindowsPackage as JSON. The fetcher's
// db_writer writes the same shape via json.dumps.
internal object WindowsPackageColumn {

    // For lists without a platform: leaves out repos that ship nothing but a ZIP
    // or MSIX. In the query, so LIMIT and the hit count stay right for callers
    // that can't save one.
    const val IS_INSTALLABLE =
        "(windows_package IS NULL OR has_installers_android OR has_installers_windows" +
            " OR has_installers_macos OR has_installers_linux)"

    private val json = Json { ignoreUnknownKeys = true }

    fun encode(value: WindowsPackage?): String? = value?.let { json.encodeToString(it) }

    fun decode(value: String?): WindowsPackage? =
        value?.let { runCatching { json.decodeFromString<WindowsPackage>(it) }.getOrNull() }
}
