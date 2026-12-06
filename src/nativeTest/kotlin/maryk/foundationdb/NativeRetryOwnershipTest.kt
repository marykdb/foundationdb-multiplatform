package maryk.foundationdb

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

class NativeRetryOwnershipTest {
    @Test
    fun cancelledBodyReturningNormallyDoesNotEnterCommit() = FoundationDbTestHarness().runAndReset {
        coroutineScope {
            val failure = CompletableDeferred<Throwable?>()
            launch {
                val outcome = runCatching {
                    executeWithRetry(database::createTransaction, needsCommit = true) { transaction ->
                        currentCoroutineContext().cancel()
                        // Any attempted commit would fail its synchronous closed-handle guard.
                        transaction.close()
                    }
                }
                failure.complete(outcome.exceptionOrNull())
            }
            assertIs<CancellationException>(failure.await())
        }
    }

    @Test
    fun cancellationAfterRetryClosesTheSingleOwnedTransaction() = FoundationDbTestHarness().runAndReset {
        coroutineScope {
            val entered = CompletableDeferred<Unit>()
            var created = 0
            var attempts = 0
            var owned: Transaction? = null
            val operation = launch {
                executeWithRetry({
                    created++
                    database.createTransaction().also { owned = it }
                }, needsCommit = true) {
                    if (++attempts == 1) throw FDBException("Injected conflict", 1020)
                    entered.complete(Unit)
                    awaitCancellation()
                }
            }
            entered.await()
            operation.cancelAndJoin()
            assertEquals(1, created)
            assertEquals(2, attempts)
            assertFailsWith<IllegalStateException> { requireNotNull(owned).handle.checkOpen() }
        }
    }
}
