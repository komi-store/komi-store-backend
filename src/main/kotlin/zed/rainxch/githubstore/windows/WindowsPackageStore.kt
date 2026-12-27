package zed.rainxch.githubstore.windows

import kotlinx.coroutines.Dispatchers
import org.jetbrains.exposed.sql.transactions.TransactionManager
import org.jetbrains.exposed.sql.transactions.experimental.newSuspendedTransaction
import java.sql.Connection

interface WindowsPackageStore {
    suspend fun verdicts(assetIds: List<Long>): Map<Long, PackageVerdict>
    suspend fun save(file: WindowsPackageFile, verdict: PackageVerdict)

    // The file could not be read this time; it stays queued until it has failed
    // a few times. The fetcher offers it again on its next run.
    suspend fun recordFailure(file: WindowsPackageFile)

    // Files nobody has opened yet, untried ones first, then the newest.
    suspend fun queued(limit: Int): List<WindowsPackageFile>
}

class PostgresWindowsPackageStore : WindowsPackageStore {

    override suspend fun verdicts(assetIds: List<Long>): Map<Long, PackageVerdict> {
        if (assetIds.isEmpty()) return emptyMap()
        return onConnection { conn ->
            conn.prepareStatement(
                "SELECT asset_id, verdict FROM windows_package_checks WHERE asset_id = ANY(?) AND verdict IS NOT NULL"
            ).use { ps ->
                ps.setArray(1, conn.createArrayOf("bigint", assetIds.toTypedArray()))
                ps.executeQuery().use { rs ->
                    buildMap {
                        while (rs.next()) put(rs.getLong(1), PackageVerdict.valueOf(rs.getString(2).uppercase()))
                    }
                }
            }
        }
    }

    override suspend fun save(file: WindowsPackageFile, verdict: PackageVerdict): Unit = onConnection { conn ->
        conn.prepareStatement(
            """
            INSERT INTO windows_package_checks (asset_id, name, url, size, verdict, checked_at)
            VALUES (?, ?, ?, ?, ?, NOW())
            ON CONFLICT (asset_id) DO UPDATE SET verdict = EXCLUDED.verdict, checked_at = EXCLUDED.checked_at
            """.trimIndent()
        ).use { ps ->
            ps.setLong(1, file.assetId)
            ps.setString(2, file.name)
            ps.setString(3, file.url)
            ps.setLong(4, file.size)
            ps.setString(5, verdict.name.lowercase())
            ps.executeUpdate()
        }
    }

    override suspend fun recordFailure(file: WindowsPackageFile): Unit = onConnection { conn ->
        conn.prepareStatement(
            """
            INSERT INTO windows_package_checks (asset_id, name, url, size, attempts)
            VALUES (?, ?, ?, ?, 1)
            ON CONFLICT (asset_id) DO UPDATE SET
                name = EXCLUDED.name,
                url = EXCLUDED.url,
                attempts = windows_package_checks.attempts + 1
            """.trimIndent()
        ).use { ps ->
            ps.setLong(1, file.assetId)
            ps.setString(2, file.name)
            ps.setString(3, file.url)
            ps.setLong(4, file.size)
            ps.executeUpdate()
        }
    }

    override suspend fun queued(limit: Int): List<WindowsPackageFile> = onConnection { conn ->
        conn.prepareStatement(
            """
            SELECT asset_id, name, url, size FROM windows_package_checks
            WHERE verdict IS NULL AND attempts < $MAX_ATTEMPTS
            ORDER BY attempts, asset_id DESC LIMIT ?
            """.trimIndent()
        ).use { ps ->
            ps.setInt(1, limit)
            ps.executeQuery().use { rs ->
                buildList {
                    while (rs.next()) {
                        add(WindowsPackageFile(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getLong(4)))
                    }
                }
            }
        }
    }

    private suspend fun <T> onConnection(block: (Connection) -> T): T =
        newSuspendedTransaction(Dispatchers.IO) {
            block(TransactionManager.current().connection.connection as Connection)
        }

    private companion object {
        const val MAX_ATTEMPTS = 3
    }
}
