package maryk.foundationdb.directory

import maryk.foundationdb.Range
import maryk.foundationdb.ReadTransaction
import maryk.foundationdb.Transaction
import maryk.foundationdb.subspace.Subspace
import maryk.foundationdb.tuple.Tuple
import kotlin.random.Random

/**
 * Port of FoundationDB's HighContentionAllocator used by the DirectoryLayer to
 * allocate unique, prefix-free directory prefixes in a contention-friendly way.
 */
internal class HighContentionAllocator(private val subspace: Subspace) {
    private val counters = subspace.get(0)
    private val recent = subspace.get(1)

    suspend fun allocate(transaction: Transaction): ByteArray {
        val snapshot = transaction.snapshot()
        while (true) {
            var start = latestWindow(snapshot)

            var windowAdvanced = false
            while (true) {
                if (windowAdvanced) {
                    transaction.clear(Range(counters.pack(), counters.get(start).pack()))
                    transaction.clear(Range(recent.pack(), recent.get(start).pack()))
                }

                val counterKey = counters.get(start).pack()
                transaction.atomicAdd(counterKey, ONE)
                val countBytes = snapshot.get(counterKey).await()
                val count = countBytes?.toLong() ?: 0L

                val window = windowSize(start)
                if (count * 2 < window) {
                    // Candidate window is sufficiently empty
                    val prefix = pickCandidate(transaction, snapshot, start, window)
                    if (prefix != null) return Tuple.from(prefix).pack()
                    // otherwise window moved, restart outer loop
                    break
                }

                start += window
                windowAdvanced = true
            }
        }
    }

    private suspend fun latestWindow(snapshot: ReadTransaction): Long {
        // Counter reads need the current window without conflicting with every concurrent increment.
        val latest = snapshot.getRange(counters.range(), 1, reverse = true).asList().await().firstOrNull()
        return latest?.let { counters.unpack(it.key).getLong(0) } ?: 0L
    }

    private suspend fun pickCandidate(transaction: Transaction, snapshot: ReadTransaction, start: Long, window: Long): Long? {
        while (true) {
            val candidate = Random.Default.nextLong(start, start + window)
            if (latestWindow(snapshot) > start) return null
            val candidateKey = recent.get(candidate).pack()
            val candidateValue = transaction.get(candidateKey).await()

            // The ordinary candidate read conflicts with a competing reservation or window clear.
            if (candidateValue == null) {
                transaction.set(candidateKey, ByteArray(0))
                transaction.addWriteConflictKey(candidateKey)
                return candidate
            }
        }
    }

    private fun windowSize(start: Long): Long = when {
        start < 255 -> 64
        start < 65_535 -> 1024
        else -> 8192
    }

    companion object {
        private val ONE = byteArrayOf(1, 0, 0, 0, 0, 0, 0, 0)

        private fun ByteArray.toLong(): Long {
            require(size == 8) { "Invalid counter size" }
            var result = 0L
            for (i in 0 until 8) {
                result = result or ((this[i].toLong() and 0xFF) shl (8 * i))
            }
            return result
        }
    }
}
