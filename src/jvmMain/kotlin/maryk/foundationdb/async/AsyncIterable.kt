package maryk.foundationdb.async

import com.apple.foundationdb.async.AsyncIterable as SdkAsyncIterable

import maryk.foundationdb.FdbFuture

internal class JavaAsyncIterable<T>(
    internal val delegate: SdkAsyncIterable<*>,
    internal val mapper: (Any?) -> T,
    private val listDelegate: () -> SdkAsyncIterable<*> = { delegate },
) : AsyncIterable<T> {
    override fun iterator(): AsyncIterator<T> =
        AsyncIterator(delegate.iterator(), mapper)

    // Own the Java cursor so cancellation reaches the active read and its cleanup.
    override fun asList(): FdbFuture<List<T>> =
        AsyncUtil.collectRemaining(AsyncIterator(listDelegate().iterator(), mapper))
}

internal fun <T> AsyncIterable(delegate: SdkAsyncIterable<*>, mapper: (Any?) -> T): AsyncIterable<T> =
    JavaAsyncIterable(delegate, mapper)
