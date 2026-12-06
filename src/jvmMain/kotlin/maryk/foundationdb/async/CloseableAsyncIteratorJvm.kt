package maryk.foundationdb.async

import com.apple.foundationdb.async.CloseableAsyncIterator as SdkCloseableAsyncIterator

internal fun <T> CloseableAsyncIterator(
    delegate: SdkCloseableAsyncIterator<*>,
    mapper: (Any?) -> T,
): CloseableAsyncIterator<T> = OwnedAsyncIterator(JavaAsyncIterator(delegate, mapper), delegate::close)
