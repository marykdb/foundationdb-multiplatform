package maryk.foundationdb

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking

internal fun <T> runBlockingWithRetry(
    createTxn: () -> Transaction,
    needsCommit: Boolean,
    block: (Transaction) -> T
): T = runBlocking {
    executeWithRetry(createTxn, needsCommit) { txn -> block(txn) }
}

internal fun <T> runAsyncWithRetry(
    createTxn: () -> Transaction,
    needsCommit: Boolean,
    block: (Transaction) -> FdbFuture<T>
): FdbFuture<T> = fdbFutureFromSuspend {
    executeWithRetry(createTxn, needsCommit) { txn -> block(txn).await() }
}

internal suspend fun <T> executeWithRetry(
    createTxn: () -> Transaction,
    needsCommit: Boolean,
    block: suspend (Transaction) -> T
): T {
    // onError resets the same native transaction while retaining its retry count,
    // timeout and backoff state. Recreating it here would reset those limits.
    val txn = createTxn()
    try {
        return txn.executeWithRetry(needsCommit, block)
    } finally {
        txn.close()
    }
}

internal suspend fun <T> Transaction.executeWithRetry(
    needsCommit: Boolean,
    block: suspend (Transaction) -> T,
): T {
    val context = currentCoroutineContext()
    while (true) {
        context.ensureActive()
        try {
            val result = block(this)
            // A body can return without suspending, even after its operation was cancelled.
            context.ensureActive()
            if (needsCommit) commit().await()
            return result
        } catch (error: FDBException) {
            context.ensureActive()
            onError(error).await()
        }
    }
}
