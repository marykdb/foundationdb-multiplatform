package maryk.foundationdb

import com.apple.foundationdb.KeyValue as JavaKeyValue
import com.apple.foundationdb.MappedKeyValue as JavaMappedKeyValue
import com.apple.foundationdb.ReadTransaction as JavaReadTransaction
import com.apple.foundationdb.async.AsyncIterable as JavaAsyncIterable
import kotlinx.coroutines.CancellationException
import maryk.foundationdb.async.AsyncIterable
import maryk.foundationdb.async.AsyncIterator
import maryk.foundationdb.async.CloseableAsyncIterator
import java.util.concurrent.atomic.AtomicBoolean
import maryk.foundationdb.async.AsyncUtil

private fun requestedRowLimit(limit: Int): Int {
    require(limit >= 0) { "Range limit must be nonnegative" }
    return if (limit in 1 until Int.MAX_VALUE) limit + 1 else limit
}

internal actual fun ReadTransaction.collectRangeInternal(
    begin: ByteArray, end: ByteArray, limit: Int, reverse: Boolean, streamingMode: StreamingMode
): FdbFuture<RangeResult> = collectRangeInternal(
    KeySelector.firstGreaterOrEqual(begin), KeySelector.firstGreaterOrEqual(end), limit, reverse, streamingMode,
)

internal actual fun ReadTransaction.collectRangeInternal(
    begin: KeySelector, end: KeySelector, limit: Int, reverse: Boolean, streamingMode: StreamingMode
): FdbFuture<RangeResult> = collectRows(
    delegate.getRange(begin.delegate, end.delegate, requestedRowLimit(limit), reverse, streamingMode.toJava()), limit,
    { KeyValue.fromDelegate(it as JavaKeyValue) }, ::RangeResult,
)

internal actual fun ReadTransaction.collectMappedRangeInternal(
    begin: ByteArray, end: ByteArray, mapper: ByteArray, limit: Int, reverse: Boolean, streamingMode: StreamingMode
): FdbFuture<MappedRangeResult> = collectMappedRangeInternal(
    KeySelector.firstGreaterOrEqual(begin), KeySelector.firstGreaterOrEqual(end), mapper, limit, reverse, streamingMode,
)

internal actual fun ReadTransaction.collectMappedRangeInternal(
    begin: KeySelector, end: KeySelector, mapper: ByteArray, limit: Int, reverse: Boolean, streamingMode: StreamingMode
): FdbFuture<MappedRangeResult> {
    val transaction = delegate
    val source = transaction.getMappedRange(begin.delegate, end.delegate, mapper.copyOf(), limit, reverse, streamingMode.toJava())
    val rows = AsyncIterable(source) { (it as JavaMappedKeyValue).toKotlinMappedKeyValue() }.asList()
    return fdbFutureFromSuspend(onCompletion = { error -> if (error is CancellationException) rows.cancel() }) {
        val values = rows.await()
        val lastKey = values.lastOrNull()?.key?.copyOf()
        // Only a primary row is needed to tell whether the result can be continued.
        // Applying the mapper to an extra row can fail on data outside the requested limit.
        val hasMore = limit > 0 && values.size == limit && transaction.hasPrimaryRowAfter(begin, end, checkNotNull(lastKey), reverse)
        MappedRangeResult(values, RangeResultSummary(lastKey, values.size, hasMore))
    }
}

private suspend fun JavaReadTransaction.hasPrimaryRowAfter(
    begin: KeySelector, end: KeySelector, lastKey: ByteArray, reverse: Boolean,
): Boolean {
    val resume = if (reverse) KeySelector.firstGreaterOrEqual(lastKey) else KeySelector.firstGreaterThan(lastKey)
    val query = getRange(
        if (reverse) begin.delegate else resume.delegate,
        if (reverse) resume.delegate else end.delegate,
        1, reverse, StreamingMode.EXACT.toJava(),
    )
    return AsyncIterable(query) { Unit }.asList().await().isNotEmpty()
}

/** Keep the requested mode and stop at the limit without mapping the lookahead row. */
private fun <T : KeyValue, R> collectRows(
    iterable: JavaAsyncIterable<*>, limit: Int, mapper: (Any?) -> T, result: (List<T>, RangeResultSummary) -> R
): FdbFuture<R> {
    val cursor = LimitedRangeIterator(AsyncIterable(iterable, mapper).iterator(), limit)
    return AsyncUtil.collectRemaining(cursor).asCompletableFuture().mapToFdbFuture { values ->
        result(values, RangeResultSummary(values.lastOrNull()?.key?.copyOf(), values.size, cursor.hasMore))
    }
}

private class LimitedRangeIterator<T>(private val source: AsyncIterator<T>, private val limit: Int) : CloseableAsyncIterator<T> {
    private val closed = AtomicBoolean(false)
    private var count = 0
    var hasMore: Boolean = false
        private set
    private val atLimit: Boolean get() = limit > 0 && count >= limit

    override fun hasNext(): Boolean = if (atLimit) {
        hasMore = source.hasNext()
        false
    } else source.hasNext()

    override fun onHasNext(): FdbFuture<Boolean> = if (atLimit) {
        source.onHasNext().asCompletableFuture().mapToFdbFuture { more -> hasMore = more; false }
    } else source.onHasNext()

    override suspend fun next(): T {
        if (atLimit) throw NoSuchElementException()
        return source.next().also { count++ }
    }
    override fun cancel() = close()
    override fun close() { if (closed.compareAndSet(false, true)) source.cancel() }
}

internal fun JavaMappedKeyValue.toKotlinMappedKeyValue(): MappedKeyValue = MappedKeyValue(
    key = key,
    value = value,
    rangeBegin = rangeBegin,
    rangeEnd = rangeEnd,
    rangeResult = rangeResult.map { KeyValue.fromDelegate(it) },
)
