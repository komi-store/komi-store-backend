package zed.rainxch.githubstore.windows

// A release file worth opening. GitHub never reuses an asset id, so a verdict
// keyed on it holds forever.
data class WindowsPackageFile(
    val assetId: Long,
    val name: String,
    val url: String,
    val size: Long,
)
