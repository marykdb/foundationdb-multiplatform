package maryk.foundationdb

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class RangeResultSummaryTest {
    @Test
    fun exposesHasMoreShortcut() {
        val summary = RangeResultSummary(lastKey = "last".encodeToByteArray(), keyCount = 5, hasMore = true)
        val rangeResult = RangeResult(
            values = listOf(KeyValue("k".encodeToByteArray(), "v".encodeToByteArray())),
            summary = summary
        )
        assertTrue(rangeResult.hasMore)
        assertEquals(summary, rangeResult.summary)
        assertEquals("last", summary.lastKey?.decodeToString())
    }

    @Test
    fun lastKeyHasContentEqualityAndIsIndependentOfReturnedRows() = FoundationDbTestHarness().runAndReset {
        val key = key("summary")
        database.run { it.set(key, byteArrayOf(1)) }
        val result = database.readSuspend { it.collectRange(Range.startsWith(key)).await() }
        val expected = RangeResultSummary(key.copyOf(), 1, false)
        assertEquals(expected, result.summary)
        assertEquals(expected.hashCode(), result.summary.hashCode())
        result.values.single().key.fill(0)
        assertContentEquals(key, result.summary.lastKey)
    }
}
