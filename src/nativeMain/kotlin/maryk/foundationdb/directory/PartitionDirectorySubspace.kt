package maryk.foundationdb.directory

/**
 * Partition-aware DirectorySubspace that delegates further directory operations
 * to a nested DirectoryLayer rooted at this partition's prefix, matching the
 * official DirectoryLayer partition semantics.
 */
internal class PartitionDirectorySubspace(
    override val prefix: ByteArray,
    path: List<String>,
    layer: ByteArray,
    parentContext: DirectoryContext
) : DirectorySubspace(prefix, path, layer, parentContext) {
    private val nestedContext = parentContext.partition(prefix, path.drop(parentContext.pathPrefix.size))

    private val nestedLayer = DirectoryLayer(nestedContext)

    override fun getDirectoryLayer(): DirectoryLayer = nestedLayer
    override fun checkUsable(): Unit = throw UnsupportedOperationException("Cannot use the root of a directory partition as a Subspace")
}
