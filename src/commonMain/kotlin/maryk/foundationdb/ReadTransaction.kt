package maryk.foundationdb

import maryk.foundationdb.async.AsyncIterable

/**
 * Read-only view of a FoundationDB transaction.
 */
expect open class ReadTransaction : ReadTransactionContext {
    open override fun <T> read(block: (ReadTransaction) -> T): T
    open override fun <T> readAsync(block: (ReadTransaction) -> FdbFuture<T>): FdbFuture<T>
    fun isSnapshot(): Boolean
    fun getKey(selector: KeySelector): FdbFuture<ByteArray>
    open fun getEstimatedRangeSizeBytes(range: Range): FdbFuture<Long>
    open fun getRangeSplitPoints(range: Range, chunkSize: Long): FdbFuture<List<ByteArray>>
    /** Returns the range endpoints and at most [limit] interior split points. A negative limit is unlimited. */
    fun getRangeSplitPoints(range: Range, chunkSize: Long, limit: Int): FdbFuture<List<ByteArray>>
    fun get(key: ByteArray): FdbFuture<ByteArray?>
    fun getRange(begin: ByteArray, end: ByteArray): AsyncIterable<KeyValue>
    fun getRange(begin: ByteArray, end: ByteArray, limit: Int): AsyncIterable<KeyValue>
    fun getRange(begin: ByteArray, end: ByteArray, limit: Int, reverse: Boolean): AsyncIterable<KeyValue>
    fun getRange(begin: ByteArray, end: ByteArray, limit: Int, reverse: Boolean, streamingMode: StreamingMode): AsyncIterable<KeyValue>
    fun getMappedRange(begin: ByteArray, end: ByteArray, mapper: ByteArray): AsyncIterable<MappedKeyValue>
    fun getMappedRange(begin: ByteArray, end: ByteArray, mapper: ByteArray, limit: Int): AsyncIterable<MappedKeyValue>
    fun getMappedRange(begin: ByteArray, end: ByteArray, mapper: ByteArray, limit: Int, reverse: Boolean): AsyncIterable<MappedKeyValue>
    fun getMappedRange(begin: ByteArray, end: ByteArray, mapper: ByteArray, limit: Int, reverse: Boolean, streamingMode: StreamingMode): AsyncIterable<MappedKeyValue>
    fun getRange(range: Range): AsyncIterable<KeyValue>
    fun getRange(range: Range, limit: Int): AsyncIterable<KeyValue>
    fun getRange(range: Range, limit: Int, reverse: Boolean): AsyncIterable<KeyValue>
    fun getRange(range: Range, limit: Int, reverse: Boolean, streamingMode: StreamingMode): AsyncIterable<KeyValue>
    fun getMappedRange(range: Range, mapper: ByteArray): AsyncIterable<MappedKeyValue>
    fun getMappedRange(range: Range, mapper: ByteArray, limit: Int): AsyncIterable<MappedKeyValue>
    fun getMappedRange(range: Range, mapper: ByteArray, limit: Int, reverse: Boolean): AsyncIterable<MappedKeyValue>
    fun getMappedRange(range: Range, mapper: ByteArray, limit: Int, reverse: Boolean, streamingMode: StreamingMode): AsyncIterable<MappedKeyValue>
    fun getRange(begin: KeySelector, end: KeySelector): AsyncIterable<KeyValue>
    fun getRange(begin: KeySelector, end: KeySelector, limit: Int, reverse: Boolean): AsyncIterable<KeyValue>
    fun getRange(begin: KeySelector, end: KeySelector, limit: Int, reverse: Boolean, streamingMode: StreamingMode): AsyncIterable<KeyValue>
    fun getMappedRange(begin: KeySelector, end: KeySelector, mapper: ByteArray): AsyncIterable<MappedKeyValue>
    fun getMappedRange(begin: KeySelector, end: KeySelector, mapper: ByteArray, limit: Int, reverse: Boolean): AsyncIterable<MappedKeyValue>
    fun getMappedRange(begin: KeySelector, end: KeySelector, mapper: ByteArray, limit: Int, reverse: Boolean, streamingMode: StreamingMode): AsyncIterable<MappedKeyValue>
    fun getReadVersion(): FdbFuture<Long>
    fun setReadVersion(version: Long)
    fun addReadConflictKeyIfNotSnapshot(key: ByteArray): Boolean
    fun addReadConflictRangeIfNotSnapshot(beginKey: ByteArray, endKey: ByteArray): Boolean
    fun snapshot(): ReadTransaction
    open fun options(): TransactionOptions
    fun getRange(begin: KeySelector, end: KeySelector, limit: Int): AsyncIterable<KeyValue>
    fun getMappedRange(begin: KeySelector, end: KeySelector, mapper: ByteArray, limit: Int): AsyncIterable<MappedKeyValue>
    fun getEstimatedRangeSizeBytes(begin: ByteArray, end: ByteArray): FdbFuture<Long>
    fun getRangeSplitPoints(begin: ByteArray, end: ByteArray, chunkSize: Long): FdbFuture<List<ByteArray>>
    /** Returns [begin], [end], and at most [limit] interior split points. A negative limit is unlimited. */
    fun getRangeSplitPoints(begin: ByteArray, end: ByteArray, chunkSize: Long, limit: Int): FdbFuture<List<ByteArray>>
    companion object {
        val ROW_LIMIT_UNLIMITED: Int
    }
}
