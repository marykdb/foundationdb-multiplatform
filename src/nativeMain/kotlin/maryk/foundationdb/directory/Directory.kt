package maryk.foundationdb.directory

import maryk.foundationdb.FdbFuture
import maryk.foundationdb.ReadTransaction
import maryk.foundationdb.ReadTransactionContext
import maryk.foundationdb.Transaction
import maryk.foundationdb.TransactionContext
import maryk.foundationdb.fdbFutureFromSuspend

internal class DirectoryAdapter(
    path: List<String>,
    layer: ByteArray,
    private val context: DirectoryContext
) : Directory {
    constructor(path: List<String> = emptyList(), layer: ByteArray = byteArrayOf()) : this(path, layer, DirectoryContext.default())
    private val storedPath = path.toList()
    private val storedLayer = layer.copyOf()
    override val path: List<String> get() = storedPath.toList()
    override val layer: ByteArray get() = storedLayer.copyOf()
    override fun getDirectoryLayer(): DirectoryLayer = DirectoryLayer(context)

    private val relativePath: List<String> get() = storedPath.drop(context.pathPrefix.size)
    private val isPartition = storedLayer.contentEquals(DirectoryLayer.PARTITION_LAYER)

    override fun createOrOpen(context: TransactionContext, subpath: List<String>, layer: ByteArray): FdbFuture<DirectorySubspace> {
        val fullPath = relativePath + subpath
        val expectedLayer = layer.copyOf()
        return runWithTransactionContext(context) { tr ->
            checkOpenPath(fullPath)
            DirectoryStore.ensureDirectory(tr, fullPath, expectedLayer, this.context)
        }
    }

    override fun open(context: ReadTransactionContext, subpath: List<String>, layer: ByteArray): FdbFuture<DirectorySubspace> {
        val fullPath = relativePath + subpath
        val expectedLayer = layer.copyOf()
        return runWithReadContext(context) { rt ->
            checkOpenPath(fullPath)
            DirectoryStore.openDirectory(rt, fullPath, expectedLayer, this.context)
                ?: throw NoSuchDirectoryException(this.context.pathPrefix + fullPath)
        }
    }

    override fun create(
        context: TransactionContext,
        subpath: List<String>,
        layer: ByteArray,
        prefix: ByteArray?
    ): FdbFuture<DirectorySubspace> {
        val fullPath = relativePath + subpath
        val expectedLayer = layer.copyOf()
        val requestedPrefix = prefix?.copyOf()
        return runWithTransactionContext(context) { tr ->
            checkOpenPath(fullPath)
            DirectoryStore.createDirectory(tr, fullPath, expectedLayer, requestedPrefix, this.context)
        }
    }

    override fun moveTo(context: TransactionContext, newPath: List<String>): FdbFuture<DirectorySubspace> {
        val requestedPath = newPath.toList()
        return runWithTransactionContext(context) { tr ->
            if (requestedPath.take(this.context.pathPrefix.size) != this.context.pathPrefix) {
                throw DirectoryMoveException(path, requestedPath, "Cannot move between directory partitions")
            }
            val destination = requestedPath.drop(this.context.pathPrefix.size)
            validateMovePaths(relativePath, destination)
            DirectoryStore.move(tr, relativePath, destination, this.context)
        }
    }

    override fun move(
        context: TransactionContext,
        oldSubpath: List<String>,
        newSubpath: List<String>
    ): FdbFuture<DirectorySubspace> {
        val source = relativePath + oldSubpath
        val dest = relativePath + newSubpath
        return runWithTransactionContext(context) { tr ->
            validateMovePaths(source, dest)
            DirectoryStore.move(tr, source, dest, this.context)
        }
    }

    override fun remove(context: TransactionContext, subpath: List<String>): FdbFuture<Unit> {
        val fullPath = relativePath + subpath
        return runWithTransactionContext(context) { tr ->
            if (!DirectoryStore.remove(tr, fullPath, this.context)) {
                throw NoSuchDirectoryException(this.context.pathPrefix + fullPath)
            }
        }
    }

    override fun removeIfExists(context: TransactionContext, subpath: List<String>): FdbFuture<Boolean> {
        val fullPath = relativePath + subpath
        return runWithTransactionContext(context) { tr -> DirectoryStore.remove(tr, fullPath, this.context) }
    }

    override fun list(context: ReadTransactionContext, subpath: List<String>): FdbFuture<List<String>> {
        val fullPath = relativePath + subpath
        return runWithReadContext(context) { rt -> DirectoryStore.listChildren(rt, fullPath, 0, this.context) }
    }

    override fun exists(context: ReadTransactionContext, subpath: List<String>): FdbFuture<Boolean> {
        val fullPath = relativePath + subpath
        return runWithReadContext(context) { rt -> DirectoryStore.exists(rt, fullPath, byteArrayOf(), this.context) }
    }

    private fun checkOpenPath(target: List<String>) {
        if (isPartition && context.layout != DirectoryLayout.LEGACY_NATIVE_FLAT_PARTITIONS && target.size == relativePath.size) {
            throw DirectoryVersionException("Cannot open root directory")
        }
    }

    private fun <T> runWithTransactionContext(context: TransactionContext, block: suspend (Transaction) -> T): FdbFuture<T> =
        when (context) {
            is Transaction -> fdbFutureFromSuspend { block(context) }
            else -> context.runAsync { txn -> fdbFutureFromSuspend { block(txn) } }
        }

    private fun <T> runWithReadContext(context: ReadTransactionContext, block: suspend (ReadTransaction) -> T): FdbFuture<T> =
        when (context) {
            is ReadTransaction -> fdbFutureFromSuspend { block(context) }
            else -> context.readAsync { rt -> fdbFutureFromSuspend { block(rt) } }
        }

    private fun validateMovePaths(source: List<String>, dest: List<String>) {
        val reason = when {
            source.isEmpty() -> "The root directory cannot be moved"
            source == dest -> "Source and destination must differ"
            dest.startsWith(source) -> "Cannot move a directory inside itself"
            else -> return
        }
        throw DirectoryMoveException(context.pathPrefix + source, context.pathPrefix + dest, reason)
    }

    private fun List<String>.startsWith(prefix: List<String>): Boolean {
        if (prefix.isEmpty() || this.size < prefix.size) return false
        for (idx in prefix.indices) {
            if (this[idx] != prefix[idx]) return false
        }
        return true
    }
}

internal fun Directory(path: List<String>, layer: ByteArray, context: DirectoryContext): Directory = DirectoryAdapter(path, layer, context)
