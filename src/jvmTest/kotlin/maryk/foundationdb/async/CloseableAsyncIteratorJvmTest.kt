package maryk.foundationdb.async

import java.util.concurrent.CompletableFuture
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class CloseableAsyncIteratorJvmTest {
    @Test
    fun closeDelegatesToUnderlyingIterator() = runBlocking {
        val delegate = RecordingCloseableIterator(listOf("x", "y"))
        val iterator = CloseableAsyncIterator(delegate) { (it as String).uppercase() }

        assertEquals("X", iterator.next())
        assertEquals("Y", iterator.next())
        iterator.cancel()
        // Closeable cancellation owns close, matching the SDK interface default and Native.
        assertEquals(0, delegate.cancelCount)
        assertEquals(1, delegate.closeCount)

        iterator.cancel()
        iterator.close()
        assertEquals(1, delegate.closeCount)
    }

    @Test
    fun observingExhaustionClosesTheJavaIterator() = runBlocking {
        for (asynchronous in listOf(false, true)) {
            val delegate = RecordingCloseableIterator(listOf("last"))
            val iterator = CloseableAsyncIterator(delegate) { it as String }
            assertEquals("last", iterator.next())
            assertFalse(if (asynchronous) iterator.onHasNext().await() else iterator.hasNext())
            assertEquals(1, delegate.closeCount)
            assertFalse(iterator.hasNext())
            assertFailsWith<NoSuchElementException> { iterator.next() }
            iterator.close()
            assertEquals(1, delegate.closeCount)
        }
    }

    @Test
    fun readinessFailureClosesTheJavaIteratorAndKeepsTheReadFailure() = runBlocking {
        val failure = IllegalStateException("read failed")
        val cleanup = IllegalArgumentException("close failed")
        val delegate = object : com.apple.foundationdb.async.CloseableAsyncIterator<Int> {
            override fun hasNext(): Boolean = throw failure
            override fun next(): Int = throw failure
            override fun onHasNext(): CompletableFuture<Boolean> = CompletableFuture.failedFuture(failure)
            override fun close(): Unit = throw cleanup
            override fun remove(): Unit = error("Unsupported")
        }
        val iterator = CloseableAsyncIterator(delegate) { it as Int }
        val thrown = assertFailsWith<IllegalStateException> { iterator.onHasNext().await() }
        assertTrue(generateSequence<Throwable>(thrown) { it.cause }.any { it === failure })
        assertEquals(listOf(cleanup), failure.suppressed.toList())
        assertFalse(iterator.hasNext())
    }
}

private class RecordingCloseableIterator<T>(
    items: List<T>
) : com.apple.foundationdb.async.CloseableAsyncIterator<T> {
    private val iterator = items.iterator()
    var closeCount = 0
    var cancelCount = 0

    override fun hasNext(): Boolean = iterator.hasNext()

    override fun next(): T = iterator.next()

    override fun onHasNext(): CompletableFuture<Boolean> =
        CompletableFuture.completedFuture(iterator.hasNext())

    override fun close() {
        closeCount++
    }

    override fun cancel() {
        cancelCount++
    }

    override fun remove() {
        // No-op for tests
    }
}
