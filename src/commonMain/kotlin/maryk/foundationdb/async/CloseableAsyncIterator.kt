@file:OptIn(ExperimentalAtomicApi::class)

package maryk.foundationdb.async

import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import maryk.foundationdb.completedFdbFuture
import maryk.foundationdb.fdbFutureFromSuspend

interface CloseableAsyncIterator<T> : AsyncIterator<T>, AutoCloseable {
    override fun close()
}

internal fun <T> ownedCloseableIterator(source: AsyncIterator<T>, closeAction: () -> Unit): CloseableAsyncIterator<T> =
    OwnedAsyncIterator(source) { try { source.cancel() } finally { closeAction() } }

internal class OwnedAsyncIterator<T>(
    private val source: AsyncIterator<T>,
    private val closeAction: () -> Unit,
) : CloseableAsyncIterator<T> {
    private val closed = AtomicInt(0)

    override fun hasNext(): Boolean {
        if (closed.load() != 0) return false
        return try {
            source.hasNext().also { if (!it) close() }
        } catch (error: Throwable) {
            closePreservingFailure(error)
            throw error
        }
    }

    override suspend fun next(): T {
        if (closed.load() != 0) throw NoSuchElementException("Iterator is closed")
        return try {
            source.next()
        } catch (error: Throwable) {
            closePreservingFailure(error)
            throw error
        }
    }

    override fun onHasNext() = if (closed.load() != 0) completedFdbFuture(false) else
        fdbFutureFromSuspend(onCompletion = { error -> if (error != null) closePreservingFailure(error) }) {
            try {
                if (closed.load() != 0) false else source.onHasNext().await().let { more ->
                    if (!more) close()
                    more && closed.load() == 0
                }
            } catch (error: Throwable) {
                closePreservingFailure(error)
                throw error
            }
        }

    private fun closePreservingFailure(error: Throwable) {
        try { close() } catch (cleanup: Throwable) {
            if (cleanup !== error) error.addSuppressed(cleanup)
        }
    }

    override fun cancel() = close()

    override fun close() {
        if (closed.compareAndSet(0, 1)) closeAction()
    }
}
