package maryk.foundationdb

import com.apple.foundationdb.async.AsyncUtil
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicReference
import java.util.function.Supplier

/** Use the same view as the caller, including replacements installed by explicit onError calls. */
internal fun <T> runBlockingWithRetry(transaction: Transaction, block: (Transaction) -> T): T {
    var attempt = transaction
    try {
        while (true) {
            try {
                val value = block(attempt)
                attempt.commit().asCompletableFuture().join()
                return value
            } catch (failure: RuntimeException) {
                attempt = attempt.retryInNewView(failure).asCompletableFuture().join()
            }
        }
    } finally {
        attempt.close()
    }
}

/** Owns the transaction independently of the cancellable result and SDK cleanup stages. */
internal fun <T> runAsyncWithRetry(
    executor: Executor,
    transaction: Transaction,
    block: (Transaction) -> FdbFuture<T>,
): FdbFuture<T> {
    val result = CompletableFuture<T>()
    val current = AtomicReference(transaction)
    val active = AtomicReference<CompletableFuture<*>?>()
    val returnValue = AtomicReference<T>()

    fun <R> track(operation: CompletableFuture<R>): CompletableFuture<R> {
        active.set(operation)
        // Cancellation can race with creating a body, commit, or retry future.
        if (result.isCancelled) operation.cancel(true)
        return operation
    }

    fun finish(failure: Throwable?) {
        val closeFailure = runCatching { current.get().close() }.exceptionOrNull()
        if (failure != null) {
            if (closeFailure != null && closeFailure !== failure) failure.addSuppressed(closeFailure)
            result.completeExceptionally(failure)
        } else if (closeFailure != null) result.completeExceptionally(closeFailure)
        else result.complete(returnValue.get())
    }

    result.whenComplete { _, _ ->
        if (result.isCancelled) {
            val attempt = current.get()
            try {
                attempt.cancel()
            } finally {
                try { attempt.close() } finally { active.get()?.cancel(true) }
            }
        }
    }

    // Keep the SDK's eager first attempt, configured executor, and onError policy.
    // Never cancel this loop or its cleanup observer: onError may still deliver a
    // replacement native handle, which Transaction owns even after cancellation.
    val loopExecutor = Executor { command ->
        try {
            executor.execute(command)
        } catch (failure: Throwable) {
            // The SDK discards the stage that dispatches the next loop iteration.
            finish(failure)
        }
    }
    val loop = AsyncUtil.whileTrue(Supplier {
        if (result.isDone) {
            CompletableFuture.completedFuture(false)
        } else {
            val attempt = current.get()
            val process = try {
                track(block(attempt).asCompletableFuture())
            } catch (failure: Throwable) {
                CompletableFuture.failedFuture(failure)
            }
            AsyncUtil.composeHandleAsync(
                process.thenComposeAsync({ value ->
                    if (result.isDone) CompletableFuture.completedFuture(false)
                    else track(attempt.commit().asCompletableFuture()).thenApply {
                        returnValue.set(value)
                        false
                    }
                }, executor),
                { value, failure ->
                    when {
                        result.isDone -> CompletableFuture.completedFuture(false)
                        failure == null -> CompletableFuture.completedFuture(value)
                        failure.unwrapCompletionLike() !is RuntimeException -> CompletableFuture.failedFuture(failure)
                        else -> track(attempt.retryInNewView(failure).asCompletableFuture()).thenApply { replacement ->
                            current.set(replacement)
                            if (result.isDone) {
                                replacement.close()
                                false
                            } else true
                        }
                    }
                }, executor,
            )
        }
    }, loopExecutor)
    loop.whenComplete { _, failure -> finish(failure) }
    return result.toFdbFuture()
}
