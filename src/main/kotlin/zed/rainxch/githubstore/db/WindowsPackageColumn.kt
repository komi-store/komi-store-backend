package zed.rainxch.githubstore.db

import kotlinx.serialization.json.Json
import zed.rainxch.githubstore.model.WindowsPackage

// repos.windows_package is TEXT holding WindowsPackage as JSON. The fetcher's
// db_writer writes the same shape via json.dumps.
internal object WindowsPackageColumn {

    private val json = Json { ignoreUnknownKeys = true }

    fun encode(value: WindowsPackage?): String? = value?.let { json.encodeToString(it) }

    fun decode(value: String?): WindowsPackage? =
        value?.let { runCatching { json.decodeFromString<WindowsPackage>(it) }.getOrNull() }
}
