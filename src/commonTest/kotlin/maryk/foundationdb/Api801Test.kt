package maryk.foundationdb

import maryk.foundationdb.options.configure
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class Api801Test {
    private val harness = FoundationDbTestHarness()

    @Test
    fun splitPointLimitCountsOnlyInteriorKeys() = harness.runAndReset {
        assertEquals(800, ApiVersion.LATEST)
        val range = Range.startsWith(prefixBytes("split801"))
        // Split points use the storage server's byte sample. Large values ensure the fixture is sampled.
        val value = ByteArray(96 * 1024)
        database.run { transaction ->
            repeat(8) { i -> transaction.set(key("split801", i.toString()), value) }
        }
        database.readSuspend { read ->
            read.options().configure { maxGrvQueueDelay(10_000) }
            assertContentEquals(value, read.get(key("split801", "7")).await())
            val uncapped = read.getRangeSplitPoints(range, chunkSize = 64 * 1024, limit = -1).await()
            val original = read.getRangeSplitPoints(range, chunkSize = 64 * 1024).await()
            assertTrue(original.size > 3, "The fixture must exercise the interior limit")
            assertEquals(original.map { it.toList() }, uncapped.map { it.toList() })

            val endpoints = read.getRangeSplitPoints(range.begin, range.end, chunkSize = 64 * 1024, limit = 0).await()
            assertEquals(2, endpoints.size)
            assertContentEquals(range.begin, endpoints.first())
            assertContentEquals(range.end, endpoints.last())

            val limited = read.snapshot().getRangeSplitPoints(range, chunkSize = 64 * 1024, limit = 1).await()
            assertEquals(3, limited.size)
            assertContentEquals(range.begin, limited.first())
            assertContentEquals(range.end, limited.last())
            assertTrue(uncapped.drop(1).dropLast(1).any { it.contentEquals(limited[1]) })
            assertFailsWith<IllegalArgumentException> { read.getRangeSplitPoints(range, chunkSize = 0, limit = 1) }
        }
    }

    @Test
    fun newNetworkAndTransactionOptionsEncodeTheSpecifiedPayloads() {
        val options = mutableListOf<Pair<Int, ByteArray?>>()
        val consumer = OptionConsumer { code, bytes -> options += code to bytes }
        NetworkOptions(consumer).setTraceIp("::1")
        TransactionOptions(consumer).configure { maxGrvQueueDelay(0x102) }

        assertEquals(listOf(84, 1103), options.map { it.first })
        assertContentEquals("::1".encodeToByteArray(), options[0].second)
        assertContentEquals(byteArrayOf(2, 1, 0, 0, 0, 0, 0, 0), options[1].second)
    }
}
