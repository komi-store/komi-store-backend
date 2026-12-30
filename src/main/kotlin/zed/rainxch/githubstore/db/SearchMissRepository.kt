package zed.rainxch.githubstore.db

import kotlinx.coroutines.Dispatchers
import org.jetbrains.exposed.sql.SqlExpressionBuilder.plus
import org.jetbrains.exposed.sql.transactions.experimental.newSuspendedTransaction
import org.jetbrains.exposed.sql.upsert
import org.slf4j.LoggerFactory
import java.security.MessageDigest
import java.sql.Connection
import java.sql.SQLException
import java.text.Normalizer
import java.time.OffsetDateTime

class SearchMissRepository {
    private val log = LoggerFactory.getLogger(SearchMissRepository::class.java)

    // Only a statistic: a failed write is logged and the search still gets its
    // answer. READ COMMITTED, so that the same miss from several searches at
    // once adds up. Under the pool's REPEATABLE READ all but the first fail
    // (SQLSTATE 40001).
    suspend fun logMiss(query: String, resultCount: Int = 0) {
        val canonical = canonicalize(query)
        if (canonical.isEmpty()) return
        val hash = sha256(canonical)
        try {
            newSuspendedTransaction(Dispatchers.IO, transactionIsolation = Connection.TRANSACTION_READ_COMMITTED) {
                maxAttempts = 1
                SearchMisses.upsert(SearchMisses.queryHash,
                    onUpdate = {
                        it[SearchMisses.missCount] = SearchMisses.missCount + 1
                        it[SearchMisses.lastSeenAt] = OffsetDateTime.now()
                        it[SearchMisses.resultCount] = resultCount
                    }
                ) {
                    it[queryHash] = hash
                    it[missCount] = 1
                    it[lastSeenAt] = OffsetDateTime.now()
                    it[SearchMisses.resultCount] = resultCount
                }
            }
        } catch (e: SQLException) {
            log.warn("Search miss not counted: {}", e.message)
        }
    }

    private fun sha256(input: String): String {
        val bytes = MessageDigest.getInstance("SHA-256").digest(input.toByteArray())
        return bytes.joinToString("") { "%02x".format(it) }.take(16)
    }

    companion object {
        fun canonicalize(query: String): String {
            val normalized = Normalizer.normalize(query, Normalizer.Form.NFKC).lowercase()
            val stripped = buildString(normalized.length) {
                for (ch in normalized) {
                    when {
                        ch.isLetterOrDigit() -> append(ch)
                        ch == '-' || ch == '_' || ch.isWhitespace() -> append(' ')
                    }
                }
            }
            return stripped.trim().replace(Regex("\\s+"), " ")
        }
    }
}
