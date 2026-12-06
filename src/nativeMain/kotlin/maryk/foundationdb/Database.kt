@file:OptIn(ExperimentalForeignApi::class, ExperimentalAtomicApi::class)

package maryk.foundationdb

import foundationdb.c.FDBDatabase
import foundationdb.c.FDBTransaction
import foundationdb.c.fdb_database_create_transaction
import foundationdb.c.fdb_database_destroy
import foundationdb.c.fdb_database_get_client_status
import foundationdb.c.fdb_database_get_main_thread_busyness
import foundationdb.c.fdb_future_get_key
import foundationdb.c.fdb_transaction_destroy
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.UByteVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocPointerTo
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.readBytes
import kotlinx.cinterop.value
import platform.posix.sched_yield
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi

actual class Database internal constructor(
    internal val handle: NativeDatabaseHandle,
    internal val events: EventKeeper? = null,
) : TransactionContext, AutoCloseable {
    internal constructor(pointer: CPointer<FDBDatabase>, events: EventKeeper? = null) : this(NativeDatabaseHandle(pointer), events)

    actual fun options(): DatabaseOptions = DatabaseOptions(handle)

    actual fun createTransaction(): Transaction = createTransactionInternal(events)

    actual fun createTransaction(events: EventKeeper): Transaction = createTransactionInternal(events)

    private fun createTransactionInternal(events: EventKeeper?): Transaction = memScoped {
        NativeEnvironment.ensureNetwork()
        val out = allocPointerTo<FDBTransaction>()
        handle.usePointer { pointer ->
            checkError(fdb_database_create_transaction(pointer, out.ptr))
        }
        val txnPointer = out.value ?: error("fdb_database_create_transaction returned null pointer")
        try {
            Transaction(txnPointer, this@Database, events)
        } catch (throwable: Throwable) {
            fdb_transaction_destroy(txnPointer)
            throw throwable
        }
    }

    actual override fun close() {
        handle.close()
    }

    actual fun getClientStatus(): FdbFuture<ByteArray> {
        val future = handle.usePointer { fdb_database_get_client_status(it) } ?: error("Missing client-status future")
        return NativeFuture(future) { native ->
            val key = allocPointerTo<UByteVar>()
            val size = alloc<IntVar>()
            checkError(fdb_future_get_key(native, key.ptr, size.ptr))
            if (size.value == 0) byteArrayOf() else key.value!!.readBytes(size.value)
        }
    }
    actual fun getMainThreadBusyness(): Double = handle.usePointer { fdb_database_get_main_thread_busyness(it) }

    actual override fun <T> run(block: (Transaction) -> T): T =
        runBlockingWithRetry(::createTransaction, needsCommit = true, block = block)

    actual override fun <T> runAsync(block: (Transaction) -> FdbFuture<T>): FdbFuture<T> =
        runAsyncWithRetry(::createTransaction, needsCommit = true, block = block)

    actual override fun <T> read(block: (ReadTransaction) -> T): T =
        runBlockingWithRetry(::createTransaction, needsCommit = false, block = block)

    actual override fun <T> readAsync(block: (ReadTransaction) -> FdbFuture<T>): FdbFuture<T> =
        runAsyncWithRetry(::createTransaction, needsCommit = false, block = block)
}

internal class NativeDatabaseHandle(private val pointer: CPointer<FDBDatabase>) {
    private val closed = AtomicInt(0)
    private val unclosedWarning = NativeUnclosedWarnings.watch("database", closed)
    private val activeUses = AtomicInt(0)

    fun checkOpen() {
        check(closed.load() == 0) { "Database is closed." }
    }

    fun <T> usePointer(block: (CPointer<FDBDatabase>) -> T): T {
        enterUse()
        try {
            return block(pointer)
        } finally {
            exitUse()
        }
    }

    fun close() {
        if (closed.compareAndSet(0, 1)) {
            while (activeUses.load() != 0) {
                sched_yield()
            }
            fdb_database_destroy(pointer)
        }
    }

    private fun enterUse() {
        while (true) {
            checkOpen()
            val current = activeUses.load()
            if (activeUses.compareAndSet(current, current + 1)) {
                if (closed.load() == 0) return
                exitUse()
                checkOpen()
            }
        }
    }

    private fun exitUse() {
        while (true) {
            val current = activeUses.load()
            if (activeUses.compareAndSet(current, current - 1)) return
        }
    }
}
