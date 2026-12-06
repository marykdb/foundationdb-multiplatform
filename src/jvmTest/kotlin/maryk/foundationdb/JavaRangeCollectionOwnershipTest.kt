package maryk.foundationdb

import com.apple.foundationdb.Database as JavaDatabase
import com.apple.foundationdb.ReadTransaction as JavaReadTransaction
import com.apple.foundationdb.Transaction as JavaTransaction
import com.apple.foundationdb.TransactionOptions as JavaTransactionOptions
import java.util.concurrent.Executor
import com.apple.foundationdb.KeyValue as JavaKeyValue
import com.apple.foundationdb.MappedKeyValue as JavaMappedKeyValue
import com.apple.foundationdb.async.AsyncIterable as JavaAsyncIterable
import com.apple.foundationdb.async.AsyncIterator as JavaAsyncIterator
import java.lang.reflect.Proxy
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class JavaRangeCollectionOwnershipTest {
    private class Rows(val count: Int, val mapped: Boolean, val wait: Boolean = false) : JavaAsyncIterable<JavaKeyValue> {
        val entered = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        val cancels = AtomicInteger()
        val reads = AtomicInteger()
        val pending = CompletableFuture<Boolean>()
        override fun iterator(): JavaAsyncIterator<JavaKeyValue> = object : JavaAsyncIterator<JavaKeyValue> {
            private var index = 0
            override fun hasNext() = index < count
            override fun next(): JavaKeyValue {
                reads.incrementAndGet()
                val key = ByteArrayUtil.encodeInt(index++.toLong())
                return if (mapped) JavaMappedKeyValue(key, byteArrayOf(1), byteArrayOf(2), byteArrayOf(3), emptyList())
                    else JavaKeyValue(key, byteArrayOf(1))
            }
            override fun onHasNext(): CompletableFuture<Boolean> {
                entered.complete(Unit)
                return if (wait) pending else CompletableFuture.completedFuture(hasNext())
            }
            override fun cancel() { cancels.incrementAndGet(); pending.cancel(false); cancelled.complete(Unit) }
            override fun remove(): Unit = throw UnsupportedOperationException()
        }
        override fun asList(): CompletableFuture<List<JavaKeyValue>> = error("Use cursor iteration")
    }

    private fun transaction(rows: Rows, primaryProbe: Rows? = null, onLimit: (Int) -> Unit = {}): ReadTransaction {
        val delegate = Proxy.newProxyInstance(JavaReadTransaction::class.java.classLoader,
            arrayOf(JavaReadTransaction::class.java)) { _, method, args ->
            check(method.name == "getRange" || method.name == "getMappedRange")
            val limit = args.filterIsInstance<Int>().single()
            require(limit >= 0)
            if (rows.mapped && method.name == "getRange") checkNotNull(primaryProbe)
            else rows.also { onLimit(limit) }
        } as JavaReadTransaction
        return ReadTransaction(delegate)
    }

    @Test fun immediatelyReadyPlainAndMappedRowsAreStackSafe() = runBlocking {
        withTimeout(10_000) {
            val plain = transaction(Rows(30_000, false)).collectRange(byteArrayOf(1), byteArrayOf(2), streamingMode = StreamingMode.WANT_ALL).await()
            assertEquals(30_000, plain.values.size)
            assertEquals(30_000, plain.summary.keyCount)
            assertFalse(plain.hasMore)
            val mapped = transaction(Rows(30_000, true)).collectMappedRange(byteArrayOf(1), byteArrayOf(2), byteArrayOf(3), streamingMode = StreamingMode.WANT_ALL).await()
            assertEquals(30_000, mapped.values.size)
            assertEquals(30_000, mapped.summary.keyCount)
            assertFalse(mapped.hasMore)
        }
    }

    @Test fun cancellingEitherCollectorCancelsItsReadAndCursorExactlyOnce() = runBlocking {
        withTimeout(10_000) {
            for (mapped in listOf(false, true)) {
                val rows = Rows(1, mapped, wait = true)
                val transaction = transaction(rows)
                val result = if (mapped) transaction.collectMappedRange(byteArrayOf(1), byteArrayOf(2), byteArrayOf(3))
                    else transaction.collectRange(byteArrayOf(1), byteArrayOf(2))
                rows.entered.await()
                result.cancel()
                rows.cancelled.await()
                assertTrue(result.isCancelled)
                assertTrue(rows.pending.isCancelled)
                assertEquals(1, rows.cancels.get())
            }
        }
    }

    @Test fun cancellingIterableAsListCancelsItsCursor() = runBlocking {
        withTimeout(10_000) {
            for (mapped in listOf(false, true)) {
                val rows = Rows(1, mapped, wait = true)
                val read = transaction(rows)
                val iterable = if (mapped) read.getMappedRange(byteArrayOf(1), byteArrayOf(2), byteArrayOf(3), 1)
                    else read.getRange(byteArrayOf(1), byteArrayOf(2), 1)

                val result = iterable.asList()
                rows.entered.await()
                result.cancel()
                rows.cancelled.await()
                assertTrue(rows.pending.isCancelled)
                assertEquals(1, rows.cancels.get())
            }
        }
    }

    @Test fun finiteAndMaximumLimitsKeepSummaryAndNeverOverflow() = runBlocking {
        var requested = 0
        val plain = transaction(Rows(3, false)) { requested = it }.collectRange(byteArrayOf(1), byteArrayOf(2), limit = Int.MAX_VALUE).await()
        assertEquals(Int.MAX_VALUE, requested)
        assertEquals(3, plain.values.size)
        val mapped = transaction(Rows(3, true)) { requested = it }.collectMappedRange(byteArrayOf(1), byteArrayOf(2), byteArrayOf(3), limit = Int.MAX_VALUE).await()
        assertEquals(Int.MAX_VALUE, requested)
        assertEquals(3, mapped.values.size)
        val limitedRows = Rows(3, false)
        val limited = transaction(limitedRows) { requested = it }.collectRange(byteArrayOf(1), byteArrayOf(2), limit = 2).await()
        assertEquals(3, requested)
        assertEquals(2, limited.values.size)
        assertEquals(2, limited.summary.keyCount)
        assertTrue(limited.hasMore)
        assertEquals(2, limitedRows.reads.get())
        val mappedRows = Rows(2, true)
        val primaryProbe = Rows(1, false)
        val limitedMapped = transaction(mappedRows, primaryProbe) { requested = it }
            .collectMappedRange(byteArrayOf(1), byteArrayOf(2), byteArrayOf(3), limit = 2).await()
        assertEquals(2, requested)
        assertEquals(2, limitedMapped.values.size)
        assertTrue(limitedMapped.hasMore)
        assertEquals(2, mappedRows.reads.get())
        assertEquals(1, primaryProbe.reads.get())
    }

    @Test fun tenantAdministrationCancellationClosesTheOwnedTransaction() {
        for (create in listOf(false, true)) {
            val source = CompletableFuture<ByteArray>()
            val closed = AtomicInteger()
            val transaction = Proxy.newProxyInstance(JavaTransaction::class.java.classLoader,
                arrayOf(JavaTransaction::class.java)) { _, method, _ ->
                when (method.name) {
                    "get" -> source
                    "options" -> JavaTransactionOptions { _, _ -> }
                    "close" -> { closed.incrementAndGet(); null }
                    "cancel" -> null
                    else -> error("Unexpected transaction operation: ${method.name}")
                }
            } as JavaTransaction
            val delegate = Proxy.newProxyInstance(JavaDatabase::class.java.classLoader,
                arrayOf(JavaDatabase::class.java)) { _, method, _ ->
                when (method.name) {
                    "createTransaction" -> transaction
                    "getExecutor" -> Executor { it.run() }
                    else -> error("Unexpected database operation: ${method.name}")
                }
            } as JavaDatabase
            val database = Database(delegate)
            val future = if (create) TenantManagement.createTenant(database, byteArrayOf(1))
                else TenantManagement.deleteTenant(database, byteArrayOf(1))
            future.cancel()
            assertTrue(source.isCancelled)
            assertEquals(1, closed.get())
        }
    }
}
