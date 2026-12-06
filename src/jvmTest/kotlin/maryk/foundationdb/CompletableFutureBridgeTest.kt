package maryk.foundationdb

import java.util.concurrent.CompletableFuture
import kotlinx.coroutines.CancellationException
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlinx.coroutines.runBlocking

class CompletableFutureBridgeTest {
    @Test
    fun mappedCancellationReachesSource() {
        val source = CompletableFuture<Int>()
        val mapped = source.mapToFdbFuture { it.toString() }
        mapped.cancel()
        assertTrue(source.isCancelled)
        assertTrue(mapped.isCancelled)
    }

    @Test
    fun sourceCancellationIsVisibleThroughMappedStages() = runBlocking {
        val source = CompletableFuture<Int>()
        val mapped = source.mapToFdbFuture { it.toString() }
        assertFalse(mapped.isCancelled)
        source.cancel(true)
        assertTrue(mapped.isDone)
        assertFailsWith<CancellationException> { mapped.awaitObserved() }
        assertTrue(mapped.isCancelled)
    }

    @Test
    fun ordinarySourceFailureDoesNotMarkMappedStageCancelled() = runBlocking {
        val source = CompletableFuture<Int>()
        val mapped = source.mapToFdbFuture { it.toString() }
        val failure = IllegalStateException("read failed")
        source.completeExceptionally(failure)
        assertTrue(mapped.isDone)
        assertFalse(mapped.isCancelled)
        assertEquals(failure, assertFailsWith<IllegalStateException> { mapped.awaitObserved() })
    }

    @Test
    fun mappedCompletionPreservesResult() = runBlocking {
        val source = CompletableFuture.completedFuture(42)
        assertEquals("42", source.mapToFdbFuture { it.toString() }.await())
    }

    @Test
    fun bridgeFutureAwait() = runBlocking {
        ensureApiVersionSelected()
        val completable = CompletableFuture.completedFuture("bridge")
        val future = completable.asFdbFuture()
        assertEquals("bridge", future.await())
    }
}
