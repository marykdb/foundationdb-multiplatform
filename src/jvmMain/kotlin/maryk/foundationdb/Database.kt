package maryk.foundationdb

import maryk.foundationdb.jvm.asJavaEventKeeper

actual class Database internal constructor(
    internal val delegate: com.apple.foundationdb.Database
) : TransactionContext, AutoCloseable {
    actual fun options(): DatabaseOptions = DatabaseOptions(delegate.options())

    actual fun createTransaction(): Transaction =
        Transaction(delegate.createTransaction())

    actual fun createTransaction(events: EventKeeper): Transaction =
        Transaction(delegate.createTransaction(delegate.executor, events.asJavaEventKeeper()))

    actual override fun close() {
        delegate.close()
    }

    actual fun getClientStatus(): FdbFuture<ByteArray> = delegate.clientStatus.toFdbFuture()
    actual fun getMainThreadBusyness(): Double = delegate.mainThreadBusyness

    actual override fun <T> run(block: (Transaction) -> T): T =
        runBlockingWithRetry(createTransaction(), block)

    actual override fun <T> runAsync(block: (Transaction) -> FdbFuture<T>): FdbFuture<T> =
        runAsyncWithRetry(delegate.executor, createTransaction(), block)

    actual override fun <T> read(block: (ReadTransaction) -> T): T =
        runBlockingWithRetry(createTransaction()) { txn -> block(ReadTransaction(txn.delegate)) }

    actual override fun <T> readAsync(block: (ReadTransaction) -> FdbFuture<T>): FdbFuture<T> =
        runAsyncWithRetry(delegate.executor, createTransaction()) { txn -> block(ReadTransaction(txn.delegate)) }
}
