package maryk.foundationdb

expect class Database : TransactionContext, AutoCloseable {
    override fun <T> run(block: (Transaction) -> T): T
    override fun <T> runAsync(block: (Transaction) -> FdbFuture<T>): FdbFuture<T>
    override fun <T> read(block: (ReadTransaction) -> T): T
    override fun <T> readAsync(block: (ReadTransaction) -> FdbFuture<T>): FdbFuture<T>
    fun options(): DatabaseOptions
    fun createTransaction(): Transaction
    /** Create a transaction that records events in the supplied keeper. */
    fun createTransaction(events: EventKeeper): Transaction
    fun getClientStatus(): FdbFuture<ByteArray>
    fun getMainThreadBusyness(): Double
    override fun close()
}
