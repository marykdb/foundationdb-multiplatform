package maryk.foundationdb.directory

import maryk.foundationdb.ByteArrayUtil
import maryk.foundationdb.FdbFuture
import maryk.foundationdb.Transaction
import maryk.foundationdb.subspace.Subspace
import maryk.foundationdb.tuple.Tuple

actual open class DirectorySubspace internal constructor(
    protected open val prefix: ByteArray,
    path: List<String>,
    layer: ByteArray,
    internal val context: DirectoryContext = DirectoryContext.default()
) : Subspace(prefix), Directory by Directory(path, layer, context) {
    private val storedPath = path.toList()
    private val storedLayer = layer.copyOf()
    actual override val path: List<String> get() = storedPath.toList()
    actual override val layer: ByteArray get() = storedLayer.copyOf()

    override fun equals(other: Any?): Boolean = this === other ||
        (other is DirectorySubspace && this::class == other::class && storedPath == other.storedPath &&
            storedLayer.contentEquals(other.storedLayer) && prefix.contentEquals(other.prefix) && getDirectoryLayer() == other.getDirectoryLayer())
    override fun hashCode(): Int = storedPath.hashCode() xor (storedLayer.contentHashCode() * 1153) xor
        (getDirectoryLayer().hashCode() * 929) xor (prefix.contentHashCode() * 419)

    actual override fun pack(): ByteArray { checkUsable(); return prefix.copyOf() }

    actual override fun pack(tuple: Tuple): ByteArray { checkUsable(); return ByteArrayUtil.join(prefix, tuple.pack()) }

    open actual fun createOrOpen(transaction: Transaction, path: List<String>): FdbFuture<DirectorySubspace> =
        createOrOpen(context = transaction, subpath = path)

    open actual fun open(transaction: Transaction, path: List<String>): FdbFuture<DirectorySubspace> =
        open(context = transaction, subpath = path)

}

actual fun DirectorySubspace.asDirectory(): Directory = this
