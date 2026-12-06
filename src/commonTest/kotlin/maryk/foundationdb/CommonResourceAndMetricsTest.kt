package maryk.foundationdb

import maryk.foundationdb.async.closeableAsyncIterator
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue

class CommonResourceAndMetricsTest {
    @Test
    fun useClosesResourcesWhenTheBlockThrows() = FoundationDbTestHarness().runAndReset {
        val failure = IllegalArgumentException("block failed")
        val connection = FDB.instance().open()
        val transaction = connection.createTransaction()
        val thrown = assertFailsWith<IllegalArgumentException> {
            connection.use {
                transaction.use { throw failure }
            }
        }
        assertSame(failure, thrown)
        assertFailsWith<IllegalStateException> { transaction.options().setTimeout(500) }
        assertFailsWith<IllegalStateException> { connection.createTransaction() }

        var closed = 0
        val iterator = closeableAsyncIterator(listOf(1, 2)) { closed++ }
        iterator.use { assertEquals(1, it.next()) }
        assertEquals(1, closed)
    }

    @Test
    fun rangeMetricsInheritTheDatabaseKeeperAndAllowAnOverride() = FoundationDbTestHarness().runAndReset {
        val prefix = Range.startsWith(prefixBytes("metrics"))
        val storedKey = key("metrics", "first")
        val inherited = MapEventKeeper()
        val explicit = MapEventKeeper()
        database.run { it.set(storedKey, byteArrayOf(42)) }

        FDB.instance().open(events = inherited).use { instrumented ->
            instrumented.readSuspend { assertEquals(1, it.getRange(prefix).asList().await().size) }
            val inheritedFetches = inherited.getCount(FdbEvent.RANGE_QUERY_FETCHES)
            assertTrue(inheritedFetches > 0)
            assertEquals(1, inherited.getCount(FdbEvent.RANGE_QUERY_RECORDS_FETCHED))

            instrumented.createTransaction(explicit).use { transaction ->
                assertEquals(1, transaction.snapshot().getRange(prefix).asList().await().size)
            }
            assertEquals(inheritedFetches, inherited.getCount(FdbEvent.RANGE_QUERY_FETCHES))
            assertTrue(explicit.getCount(FdbEvent.RANGE_QUERY_FETCHES) > 0)
            assertEquals(1, explicit.getCount(FdbEvent.RANGE_QUERY_RECORDS_FETCHED))
        }
    }
}
