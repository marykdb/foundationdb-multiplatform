package maryk.foundationdb.core

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import maryk.foundationdb.FoundationDbTestHarness
import maryk.foundationdb.StreamingMode
import maryk.foundationdb.collectMappedRange
import maryk.foundationdb.decodeToUtf8
import maryk.foundationdb.readSuspend
import maryk.foundationdb.runSuspend
import maryk.foundationdb.subspace.Subspace
import maryk.foundationdb.tuple.Tuple

class MappedRangeTest {
    private val harness = FoundationDbTestHarness()

    @Test
    fun collectMappedRangeReturnsSecondaryResults() = harness.runAndReset {
        val records = Subspace(keyTuple("records"))
        val index = Subspace(keyTuple("index"))

        database.runSuspend { txn ->
            txn.set(records.pack(Tuple.from("alpha")), "A".encodeToByteArray())
            txn.set(records.pack(Tuple.from("beta")), "B".encodeToByteArray())
            txn.set(index.pack(Tuple.from("alpha")), byteArrayOf())
            txn.set(index.pack(Tuple.from("beta")), byteArrayOf())
        }

        val mapper = Tuple.from(namespace, "records", "{K[2]}", "{...}").pack()

        val result = database.runSuspend { txn ->
            txn.collectMappedRange(
                range = index.range(),
                mapper = mapper,
                streamingMode = StreamingMode.WANT_ALL
            ).await()
        }

        assertEquals(2, result.values.size)
        val first = result.values.first()
        assertContentEquals(index.pack(Tuple.from("alpha")), first.key)
        assertEquals(1, first.rangeResult.size)
        assertContentEquals(records.pack(Tuple.from("alpha")), first.rangeResult.first().key)
        assertEquals("A", first.rangeResult.first().value.decodeToUtf8())
        assertEquals(false, result.summary.hasMore)
    }

    @Test
    fun collectMappedRangeHonorsLimit() = harness.runAndReset {
        val records = Subspace(keyTuple("records-limit"))
        val index = Subspace(keyTuple("index-limit"))

        database.runSuspend { txn ->
            repeat(3) { idx ->
                txn.set(records.pack(Tuple.from("item-$idx")), "value-$idx".encodeToByteArray())
                txn.set(index.pack(Tuple.from("item-$idx")), byteArrayOf())
            }
        }

        val mapper = Tuple.from(namespace, "records-limit", "{K[2]}", "{...}").pack()

        val limited = database.runSuspend { txn ->
            txn.collectMappedRange(
                begin = index.range().begin,
                end = index.range().end,
                mapper = mapper,
                limit = 1,
                streamingMode = StreamingMode.WANT_ALL
            ).await()
        }

        assertEquals(1, limited.values.size)
        assertEquals(1, limited.summary.keyCount)
        assertContentEquals(index.pack(Tuple.from("item-0")), limited.values.first().key)
    }

    @Test
    fun summaryLookaheadDoesNotMapARecordBeyondTheLimit() = harness.runAndReset {
        val records = Subspace(keyTuple("lookahead-records"))
        val index = Subspace(keyTuple("lookahead-index"))
        val valid = index.pack(Tuple.from("a", "record"))
        val missingMapperField = index.pack(Tuple.from("b"))
        database.run { transaction ->
            transaction.set(valid, byteArrayOf())
            transaction.set(missingMapperField, byteArrayOf())
            transaction.set(records.pack("record"), byteArrayOf(1))
        }
        val mapper = Tuple.from(namespace, "lookahead-records", "{K[3]}", "{...}").pack()
        try {
            val result = database.readSuspend {
                it.collectMappedRange(index.range(), mapper, limit = 1, streamingMode = StreamingMode.EXACT).await()
            }
            assertContentEquals(valid, result.values.single().key)
            assertContentEquals(byteArrayOf(1), result.values.single().rangeResult.single().value)
            assertTrue(result.hasMore)
        } finally {
            database.run { it.clear(index.range()); it.clear(records.range()) }
        }
    }
}
