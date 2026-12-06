package maryk.foundationdb

import com.apple.foundationdb.KeyValue as JavaKeyValue
import com.apple.foundationdb.MappedKeyValue as JavaMappedKeyValue
import com.apple.foundationdb.async.AsyncIterable as JavaIterable
import maryk.foundationdb.async.AsyncIterable
import maryk.foundationdb.async.JavaAsyncIterable

actual open class ReadTransaction internal constructor(
    internal open val delegate: com.apple.foundationdb.ReadTransaction
) : ReadTransactionContext {
    private fun <T> wrapRange(
        limit: Int,
        mode: StreamingMode,
        query: (StreamingMode) -> JavaIterable<*>,
        mapper: (Any?) -> T,
    ): AsyncIterable<T> {
        val iterable = query(mode)
        val listMode = listStreamingMode(mode, limit)
        return JavaAsyncIterable(iterable, mapper) {
            if (listMode == mode) iterable else query(listMode)
        }
    }

    actual fun get(key: ByteArray): FdbFuture<ByteArray?> =
        delegate.get(key).toOperationFdbFuture()

    actual fun getRange(begin: ByteArray, end: ByteArray): AsyncIterable<KeyValue> =
        getRange(begin, end, 0, false)

    actual fun getRange(begin: ByteArray, end: ByteArray, limit: Int): AsyncIterable<KeyValue> =
        getRange(begin, end, limit, false)

    actual fun getRange(begin: ByteArray, end: ByteArray, limit: Int, reverse: Boolean): AsyncIterable<KeyValue> =
        getRange(begin, end, limit, reverse, StreamingMode.ITERATOR)

    actual fun getRange(
        begin: ByteArray,
        end: ByteArray,
        limit: Int,
        reverse: Boolean,
        streamingMode: StreamingMode
    ): AsyncIterable<KeyValue> =
        getRange(KeySelector.firstGreaterOrEqual(begin), KeySelector.firstGreaterOrEqual(end), limit, reverse, streamingMode)

    actual fun getMappedRange(begin: ByteArray, end: ByteArray, mapper: ByteArray): AsyncIterable<MappedKeyValue> =
        getMappedRange(begin, end, mapper, limit = 0)

    actual fun getMappedRange(begin: ByteArray, end: ByteArray, mapper: ByteArray, limit: Int): AsyncIterable<MappedKeyValue> =
        getMappedRange(begin, end, mapper, limit, reverse = false)

    actual fun getMappedRange(
        begin: ByteArray,
        end: ByteArray,
        mapper: ByteArray,
        limit: Int,
        reverse: Boolean
    ): AsyncIterable<MappedKeyValue> =
        getMappedRange(begin, end, mapper, limit, reverse, StreamingMode.ITERATOR)

    actual fun getMappedRange(
        begin: ByteArray,
        end: ByteArray,
        mapper: ByteArray,
        limit: Int,
        reverse: Boolean,
        streamingMode: StreamingMode
    ): AsyncIterable<MappedKeyValue> =
        getMappedRange(
            KeySelector.firstGreaterOrEqual(begin),
            KeySelector.firstGreaterOrEqual(end),
            mapper,
            limit,
            reverse,
            streamingMode
        )

    actual fun getRange(range: Range): AsyncIterable<KeyValue> =
        getRange(range.begin, range.end)

    actual fun getRange(range: Range, limit: Int): AsyncIterable<KeyValue> =
        getRange(range.begin, range.end, limit)

    actual fun getRange(range: Range, limit: Int, reverse: Boolean): AsyncIterable<KeyValue> =
        getRange(range.begin, range.end, limit, reverse)

    actual fun getRange(
        range: Range,
        limit: Int,
        reverse: Boolean,
        streamingMode: StreamingMode
    ): AsyncIterable<KeyValue> =
        getRange(range.begin, range.end, limit, reverse, streamingMode)

    actual fun getMappedRange(range: Range, mapper: ByteArray): AsyncIterable<MappedKeyValue> =
        getMappedRange(range, mapper, limit = 0)

    actual fun getMappedRange(range: Range, mapper: ByteArray, limit: Int): AsyncIterable<MappedKeyValue> =
        getMappedRange(range, mapper, limit, reverse = false)

    actual fun getMappedRange(
        range: Range,
        mapper: ByteArray,
        limit: Int,
        reverse: Boolean
    ): AsyncIterable<MappedKeyValue> =
        getMappedRange(range, mapper, limit, reverse, StreamingMode.ITERATOR)

    actual fun getMappedRange(
        range: Range,
        mapper: ByteArray,
        limit: Int,
        reverse: Boolean,
        streamingMode: StreamingMode
    ): AsyncIterable<MappedKeyValue> =
        getMappedRange(range.begin, range.end, mapper, limit, reverse, streamingMode)

    actual fun getRange(begin: KeySelector, end: KeySelector): AsyncIterable<KeyValue> =
        getRange(begin, end, 0, false)

    actual fun getRange(begin: KeySelector, end: KeySelector, limit: Int, reverse: Boolean): AsyncIterable<KeyValue> =
        getRange(begin, end, limit, reverse, StreamingMode.ITERATOR)

    actual fun getRange(
        begin: KeySelector,
        end: KeySelector,
        limit: Int,
        reverse: Boolean,
        streamingMode: StreamingMode
    ): AsyncIterable<KeyValue> {
        val transaction = delegate
        return wrapRange(checkedRangeLimit(limit), streamingMode,
            { mode -> transaction.getRange(begin.delegate, end.delegate, limit, reverse, mode.toJava()) },
            { KeyValue.fromDelegate(it as JavaKeyValue) },
        )
    }

    actual fun getMappedRange(begin: KeySelector, end: KeySelector, mapper: ByteArray): AsyncIterable<MappedKeyValue> =
        getMappedRange(begin, end, mapper, limit = 0, reverse = false)

    actual fun getMappedRange(
        begin: KeySelector,
        end: KeySelector,
        mapper: ByteArray,
        limit: Int,
        reverse: Boolean
    ): AsyncIterable<MappedKeyValue> =
        getMappedRange(begin, end, mapper, limit, reverse, StreamingMode.ITERATOR)

    actual fun getMappedRange(
        begin: KeySelector,
        end: KeySelector,
        mapper: ByteArray,
        limit: Int,
        reverse: Boolean,
        streamingMode: StreamingMode
    ): AsyncIterable<MappedKeyValue> {
        val transaction = delegate
        val mapping = mapper.copyOf()
        return wrapRange(checkedRangeLimit(limit), streamingMode,
            { mode -> transaction.getMappedRange(begin.delegate, end.delegate, mapping, limit, reverse, mode.toJava()) },
            { (it as JavaMappedKeyValue).toKotlinMappedKeyValue() },
        )
    }

    actual fun getReadVersion(): FdbFuture<Long> =
        delegate.getReadVersion().toFdbFuture()

    actual fun setReadVersion(version: Long) {
        delegate.setReadVersion(version)
    }

    actual fun addReadConflictKeyIfNotSnapshot(key: ByteArray): Boolean =
        delegate.addReadConflictKeyIfNotSnapshot(key)

    actual fun addReadConflictRangeIfNotSnapshot(beginKey: ByteArray, endKey: ByteArray): Boolean =
        delegate.addReadConflictRangeIfNotSnapshot(beginKey, endKey)

    actual fun snapshot(): ReadTransaction =
        ReadTransaction(delegate.snapshot())

    actual open fun options(): TransactionOptions = TransactionOptions(delegate.options())

    actual open override fun <T> read(block: (ReadTransaction) -> T): T = block(this)
    actual open override fun <T> readAsync(block: (ReadTransaction) -> FdbFuture<T>): FdbFuture<T> =
        try { block(this) } catch (error: Throwable) { failedFdbFuture(error) }

    actual fun isSnapshot(): Boolean = delegate.isSnapshot
    actual fun getKey(selector: KeySelector): FdbFuture<ByteArray> = delegate.getKey(selector.delegate).toFdbFuture()
    actual open fun getEstimatedRangeSizeBytes(range: Range): FdbFuture<Long> =
        delegate.getEstimatedRangeSizeBytes(range.delegate).toFdbFuture()
    actual open fun getRangeSplitPoints(range: Range, chunkSize: Long): FdbFuture<List<ByteArray>> {
        require(chunkSize > 0)
        return delegate.getRangeSplitPoints(range.delegate, chunkSize).mapToFdbFuture { result -> result.keys.map { it.copyOf() } }
    }

    @ExperimentalBlobGranules
    actual fun getBlobGranuleRanges(range: Range, rowLimit: Int): FdbFuture<List<Range>> =
        delegate.getBlobGranuleRanges(range.begin, range.end, rowLimit).mapToFdbFuture { result ->
            result.keyRanges.map { Range(it.begin.copyOf(), it.end.copyOf()) }
        }


    actual fun getRange(begin: KeySelector, end: KeySelector, limit: Int): AsyncIterable<KeyValue> = getRange(begin, end, limit, false)
    actual fun getMappedRange(begin: KeySelector, end: KeySelector, mapper: ByteArray, limit: Int): AsyncIterable<MappedKeyValue> = getMappedRange(begin, end, mapper, limit, false)
    actual fun getEstimatedRangeSizeBytes(begin: ByteArray, end: ByteArray): FdbFuture<Long> = getEstimatedRangeSizeBytes(Range(begin, end))
    actual fun getRangeSplitPoints(begin: ByteArray, end: ByteArray, chunkSize: Long): FdbFuture<List<ByteArray>> = getRangeSplitPoints(Range(begin, end), chunkSize)
    @ExperimentalBlobGranules
    actual fun getBlobGranuleRanges(begin: ByteArray, end: ByteArray, rowLimit: Int): FdbFuture<List<Range>> = getBlobGranuleRanges(Range(begin, end), rowLimit)
    actual companion object {
        actual val ROW_LIMIT_UNLIMITED: Int = com.apple.foundationdb.ReadTransaction.ROW_LIMIT_UNLIMITED
    }
}
