package maryk.foundationdb

data class RangeResultSummary(
    val lastKey: ByteArray?,
    val keyCount: Int,
    val hasMore: Boolean
) {
    override fun equals(other: Any?): Boolean = this === other ||
        (other is RangeResultSummary && lastKey.contentEquals(other.lastKey) && keyCount == other.keyCount && hasMore == other.hasMore)

    override fun hashCode(): Int = 31 * (31 * lastKey.contentHashCode() + keyCount) + hasMore.hashCode()
}

data class RangeResult(
    val values: List<KeyValue>,
    val summary: RangeResultSummary
) {
    val hasMore: Boolean get() = summary.hasMore
}

fun ReadTransaction.collectRange(
    begin: ByteArray,
    end: ByteArray,
    limit: Int = 0,
    reverse: Boolean = false,
    streamingMode: StreamingMode = StreamingMode.ITERATOR
): FdbFuture<RangeResult> {
    checkedRangeLimit(limit)
    return collectRangeInternal(begin, end, limit, reverse, streamingMode)
}

fun ReadTransaction.collectRange(
    range: Range,
    limit: Int = 0,
    reverse: Boolean = false,
    streamingMode: StreamingMode = StreamingMode.ITERATOR
): FdbFuture<RangeResult> = collectRange(range.begin, range.end, limit, reverse, streamingMode)

fun ReadTransaction.collectRange(
    begin: KeySelector,
    end: KeySelector,
    limit: Int = 0,
    reverse: Boolean = false,
    streamingMode: StreamingMode = StreamingMode.ITERATOR
): FdbFuture<RangeResult> {
    checkedRangeLimit(limit)
    return collectRangeInternal(begin, end, limit, reverse, streamingMode)
}

internal expect fun ReadTransaction.collectRangeInternal(
    begin: ByteArray,
    end: ByteArray,
    limit: Int,
    reverse: Boolean,
    streamingMode: StreamingMode
): FdbFuture<RangeResult>

internal expect fun ReadTransaction.collectRangeInternal(
    begin: KeySelector,
    end: KeySelector,
    limit: Int,
    reverse: Boolean,
    streamingMode: StreamingMode
): FdbFuture<RangeResult>

internal fun checkedRangeLimit(limit: Int): Int {
    require(limit >= 0) { "Range limit must be nonnegative" }
    return limit
}

internal fun listStreamingMode(mode: StreamingMode, limit: Int): StreamingMode = when {
    mode != StreamingMode.ITERATOR -> mode
    limit == 0 -> StreamingMode.WANT_ALL
    else -> StreamingMode.EXACT
}
