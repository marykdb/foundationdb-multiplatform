package maryk.foundationdb.directory

import maryk.foundationdb.Range
import maryk.foundationdb.ReadTransaction
import maryk.foundationdb.StreamingMode
import maryk.foundationdb.Transaction
import maryk.foundationdb.collectRange
import maryk.foundationdb.nextKey
import maryk.foundationdb.subspace.Subspace

internal object DirectoryStore {
    private val VERSION_BYTES = byteArrayOf(
        1, 0, 0, 0, // major
        0, 0, 0, 0, // minor
        0, 0, 0, 0  // patch
    )

    // Matches stored metadata: child pointers are at tuple (0, name)
    private const val SUB_DIR_KEY = 0
    private val VERSION_KEY = "version".encodeToByteArray()
    private val LAYER_KEY = "layer".encodeToByteArray()
    private val HCA_KEY = "hca".encodeToByteArray()
    private val PARTITION_LAYER = "partition".encodeToByteArray()

    private data class Node(
        val subspace: Subspace?,
        val path: List<String>,
        val layer: ByteArray = byteArrayOf(),
        val exists: Boolean = false
    )

    suspend fun ensureDirectory(
        transaction: Transaction,
        path: List<String>,
        layer: ByteArray,
        context: DirectoryContext
    ): DirectorySubspace = createOrOpenInternal(transaction, path, layer, prefixOverride = null, allowOpen = true, context = context)

    suspend fun createDirectory(
        transaction: Transaction,
        path: List<String>,
        layer: ByteArray,
        prefixOverride: ByteArray? = null,
        context: DirectoryContext
    ): DirectorySubspace = createOrOpenInternal(transaction, path, layer, prefixOverride, allowOpen = false, context = context)

    suspend fun openDirectory(readTransaction: ReadTransaction, path: List<String>, layer: ByteArray, context: DirectoryContext): DirectorySubspace? {
        verifyVersion(readTransaction, writeAccess = false, context = context)
        route(readTransaction, path, context, false)?.let { return openDirectory(readTransaction, it.second, layer, it.first) }
        if (path.isEmpty()) throw DirectoryVersionException("Cannot open root directory")
        val node = find(readTransaction, path, context)
        if (!node.exists) return null
        validateLayer(node.layer, layer, path, context)
        if (node.layer.contentEquals(PARTITION_LAYER)) validatePartitionLayout(readTransaction, dataPrefix(node.subspace!!, context), context, path)
        return buildDirectorySubspace(node, context)
    }

    suspend fun exists(readTransaction: ReadTransaction, path: List<String>, layer: ByteArray, context: DirectoryContext): Boolean {
        verifyVersion(readTransaction, writeAccess = false, context = context)
        route(readTransaction, path, context, false)?.let { return exists(readTransaction, it.second, layer, it.first) }
        val node = find(readTransaction, path, context)
        if (!node.exists) return false
        validateLayer(node.layer, layer, path, context)
        if (node.layer.contentEquals(PARTITION_LAYER)) validatePartitionLayout(readTransaction, dataPrefix(node.subspace!!, context), context, path)
        return true
    }

    suspend fun remove(transaction: Transaction, path: List<String>, context: DirectoryContext): Boolean {
        requireWritableLayout(context)
        verifyVersion(transaction, writeAccess = true, context = context)
        route(transaction, path, context, false)?.let { return remove(transaction, it.second, it.first) }
        if (path.isEmpty()) throw DirectoryVersionException("Cannot remove root directory")
        val node = find(transaction, path, context)
        if (!node.exists) return false
        if (node.layer.contentEquals(PARTITION_LAYER)) validatePartitionLayout(transaction, dataPrefix(node.subspace!!, context), context, path)
        val ranges = mutableListOf<Range>()
        collectRemovalRanges(transaction, node.subspace!!, context, path, ranges)
        val parentKey = parentPointer(transaction, path, context)
        // A caller may handle a layout/read failure and still commit other work.
        // Resolve and validate the entire subtree before staging the first clear.
        for (range in ranges) transaction.clear(range)
        transaction.clear(parentKey)
        return true
    }

    suspend fun listChildren(readTransaction: ReadTransaction, path: List<String>, limit: Int, context: DirectoryContext): List<String> {
        verifyVersion(readTransaction, writeAccess = false, context = context)
        route(readTransaction, path, context, true)?.let { return listChildren(readTransaction, it.second, limit, it.first) }
        val node = find(readTransaction, path, context)
        if (!node.exists) throw NoSuchDirectoryException(context.pathPrefix + path)
        val subdir = node.subspace!!.get(SUB_DIR_KEY)
        val range = subdir.range()
        val result = readTransaction.collectRange(range.begin, range.end, limit, reverse = false, streamingMode = StreamingMode.WANT_ALL).await()
        return result.values.map { kv -> subdir.unpack(kv.key).getString(0) }
    }

    suspend fun move(transaction: Transaction, oldPath: List<String>, newPath: List<String>, context: DirectoryContext): DirectorySubspace {
        requireWritableLayout(context)
        val missingVersionKey = checkVersion(transaction, writeAccess = true, context = context)
        val oldRoute = route(transaction, oldPath, context, false)
        val oldNode = if (oldRoute == null) {
            find(transaction, oldPath, context).also { node ->
                if (!node.exists) throw NoSuchDirectoryException(context.pathPrefix + oldPath)
                if (node.layer.contentEquals(PARTITION_LAYER)) {
                    validatePartitionLayout(transaction, dataPrefix(checkNotNull(node.subspace), context), context, oldPath)
                }
            }
        } else null
        val newRoute = route(transaction, newPath, context, false)
        if (oldRoute != null || newRoute != null) {
            if (oldRoute == null || newRoute == null || oldRoute.first.pathPrefix != newRoute.first.pathPrefix) {
                throw DirectoryMoveException(context.pathPrefix + oldPath, context.pathPrefix + newPath, "Cannot move between directory partitions")
            }
            val moved = move(transaction, oldRoute.second, newRoute.second, oldRoute.first)
            if (missingVersionKey != null) transaction.set(missingVersionKey, VERSION_BYTES)
            return moved
        }
        val newNode = find(transaction, newPath, context)
        if (newNode.exists) {
            if (newNode.layer.contentEquals(PARTITION_LAYER)) {
                validatePartitionLayout(transaction, dataPrefix(checkNotNull(newNode.subspace), context), context, newPath)
            }
            throw DirectoryAlreadyExistsException(context.pathPrefix + newPath)
        }

        val newParentPath = newPath.dropLast(1)
        val newParent = find(transaction, newParentPath, context)
        if (!newParent.exists) throw NoSuchDirectoryException(context.pathPrefix + newParentPath)

        val source = checkNotNull(oldNode)
        val prefix = dataPrefix(checkNotNull(source.subspace), context)

        // update parent pointers
        val oldKey = parentPointer(transaction, oldPath, context)
        val parentSubdir = newParent.subspace!!.get(SUB_DIR_KEY)
        val newKey = parentSubdir.pack(newPath.last())
        if (missingVersionKey != null) transaction.set(missingVersionKey, VERSION_BYTES)
        transaction.set(newKey, prefix)
        transaction.clear(oldKey)

        return buildDirectorySubspace(Node(nodeWithPrefix(prefix, context), newPath, source.layer, true), context)
    }

    private suspend fun createOrOpenInternal(
        transaction: Transaction,
        path: List<String>,
        layer: ByteArray,
        prefixOverride: ByteArray?,
        allowOpen: Boolean,
        context: DirectoryContext
    ): DirectorySubspace {
        verifyVersion(transaction, writeAccess = false, context = context)
        route(transaction, path, context, false)?.let {
            return createOrOpenInternal(transaction, it.second, layer, prefixOverride, allowOpen, it.first)
        }
        if (path.isEmpty()) throw DirectoryVersionException("Cannot open root directory")

        if (prefixOverride != null && !context.allowManualPrefixes) {
            throw DirectoryVersionException("Manual prefixes not enabled for this directory layer")
        }
        if (context.layout != DirectoryLayout.LEGACY_NATIVE_FLAT_PARTITIONS) {
            // Native callers use createOrOpen as a writable directory check at startup.
            verifyVersion(transaction, writeAccess = true, context = context)
        }

        val existing = find(transaction, path, context)
        if (existing.exists) {
            if (existing.layer.contentEquals(PARTITION_LAYER)) validatePartitionLayout(transaction, dataPrefix(existing.subspace!!, context), context, path)
            if (!allowOpen) throw DirectoryAlreadyExistsException(context.pathPrefix + path)
            validateLayer(existing.layer, layer, path, context)
            return buildDirectorySubspace(existing, context)
        }

        requireWritableLayout(context)

        // Check a requested prefix before creating missing parent directories.
        if (prefixOverride != null && !isPrefixFree(transaction, prefixOverride, context)) {
            throw DirectoryVersionException("Directory prefix not free")
        }
        val parentNode = ensureParent(transaction, path, context)
        val prefix = prefixOverride ?: allocatePrefix(transaction, context)
        if (!isPrefixFree(transaction, prefix, context = context)) {
            throw DirectoryVersionException("Directory prefix not free")
        }
        // Manual prefixes may register keys that were intentionally written before the directory.
        if (prefixOverride == null || context.layout == DirectoryLayout.LEGACY_NATIVE) {
            ensurePrefixEmpty(transaction, prefix)
        }

        val nodeSubspace = nodeWithPrefix(prefix, context)
        val parentSubdir = parentNode.get(SUB_DIR_KEY)
        transaction.set(parentSubdir.pack(path.last()), prefix)
        transaction.set(nodeSubspace.pack(LAYER_KEY), layer)

        return buildDirectorySubspace(Node(nodeSubspace, path, layer, exists = true), context)
    }

    private suspend fun ensureParent(transaction: Transaction, path: List<String>, context: DirectoryContext): Subspace {
        return if (path.size == 1) {
            rootNode(context)
        } else {
            val parentPath = path.dropLast(1)
            ensureDirectory(transaction, parentPath, ByteArray(0), context).let { nodeWithPrefix(it.pack(), context) }
        }
    }

    private suspend fun allocatePrefix(transaction: Transaction, context: DirectoryContext): ByteArray =
        HighContentionAllocator(rootNode(context).get(HCA_KEY)).allocate(transaction).let { context.contentSubspace.getKey() + it }

    private fun nodeWithPrefix(prefix: ByteArray, context: DirectoryContext): Subspace = context.nodeSubspace.get(prefix)

    private fun requireWritableLayout(context: DirectoryContext) {
        if (context.layout == DirectoryLayout.LEGACY_NATIVE_FLAT_PARTITIONS) throw DirectoryVersionException("Legacy flat partition layout is read-only; copy and verify it into a canonical layer before writing")
    }

    private suspend fun validatePartitionLayout(readTransaction: ReadTransaction, prefix: ByteArray, context: DirectoryContext, path: List<String>) {
        val flatRange = nodeWithPrefix(prefix, context).get(SUB_DIR_KEY).range()
        val hasFlatChildren = readTransaction.getRange(flatRange, 1).asList().await().isNotEmpty()
        if (context.layout == DirectoryLayout.LEGACY_NATIVE_FLAT_PARTITIONS) {
            for (layout in listOf(DirectoryLayout.JAVA_CANONICAL, DirectoryLayout.LEGACY_NATIVE)) {
                val nested = context.copy(layout = layout).partition(prefix, emptyList())
                if (readTransaction.get(rootNode(nested).pack(VERSION_KEY)).await() != null) throw DirectoryVersionException("Mixed flat and nested partition layouts require explicit reconciliation before migration")
            }
            return
        }
        if (hasFlatChildren) throw DirectoryMigrationRequiredException(context.pathPrefix + path, DirectoryLayout.LEGACY_NATIVE_FLAT_PARTITIONS)
        val selected = context.partition(prefix, emptyList())
        val otherLayout = if (context.layout == DirectoryLayout.JAVA_CANONICAL) DirectoryLayout.LEGACY_NATIVE else DirectoryLayout.JAVA_CANONICAL
        val other = context.copy(layout = otherLayout).partition(prefix, emptyList())
        val otherVersion = readTransaction.get(rootNode(other).pack(VERSION_KEY)).await()
        if (otherVersion != null) {
            val selectedVersion = readTransaction.get(rootNode(selected).pack(VERSION_KEY)).await()
            if (selectedVersion == null) {
                if (context.layout == DirectoryLayout.JAVA_CANONICAL) throw DirectoryMigrationRequiredException(context.pathPrefix + path, otherLayout)
                throw DirectoryVersionException("Partition metadata uses the canonical layout; open it through the canonical directory API")
            }
            throw DirectoryVersionException("Partition contains both legacy and canonical metadata; resolve the mixed layout explicitly")
        }
    }

    private suspend fun route(readTransaction: ReadTransaction, path: List<String>, context: DirectoryContext, includeLast: Boolean): Pair<DirectoryContext, List<String>>? {
        val count = if (includeLast) path.size else path.size - 1
        var node = Node(subspace = rootNode(context), path = emptyList(), exists = true)
        for (index in 0 until count) {
            node = findChild(readTransaction, checkNotNull(node.subspace), path, index, context)
            if (!node.exists) return null
            if (node.layer.contentEquals(PARTITION_LAYER)) {
                val prefix = dataPrefix(checkNotNull(node.subspace), context)
                validatePartitionLayout(readTransaction, prefix, context, node.path)
                if (context.layout == DirectoryLayout.LEGACY_NATIVE_FLAT_PARTITIONS) continue
                return context.partition(prefix, node.path) to path.drop(index + 1)
            }
        }
        return null
    }

    private suspend fun find(readTransaction: ReadTransaction, path: List<String>, context: DirectoryContext): Node {
        var node = Node(subspace = rootNode(context), path = emptyList(), exists = true)
        for (index in path.indices) {
            node = findChild(readTransaction, checkNotNull(node.subspace), path, index, context)
            if (!node.exists) return node
        }
        return node
    }

    private suspend fun findChild(
        readTransaction: ReadTransaction,
        parent: Subspace,
        path: List<String>,
        index: Int,
        context: DirectoryContext,
    ): Node {
        val childKey = parent.get(SUB_DIR_KEY).pack(path[index])
        val currentPath = path.subList(0, index + 1)
        val prefix = readTransaction.get(childKey).await() ?: return Node(subspace = null, path = currentPath, exists = false)
        return loadMetadata(readTransaction, nodeWithPrefix(prefix, context), currentPath)
    }

    private suspend fun loadMetadata(readTransaction: ReadTransaction, subspace: Subspace, path: List<String>): Node {
        val layerKey = subspace.pack(LAYER_KEY)
        val layerBytes = readTransaction.get(layerKey).await()
        if (layerBytes != null) {
            return Node(subspace, path, layerBytes, true)
        }

        // Keep compatibility with older writers that could omit the layer key, but avoid treating a
        // stale pointer to a fully removed node as an existing directory.
        val hasAnyMetadata = readTransaction.collectRange(
            subspace.range().begin,
            subspace.range().end,
            limit = 1,
            reverse = false,
            streamingMode = StreamingMode.WANT_ALL
        ).await().values.isNotEmpty()
        return Node(subspace, path, byteArrayOf(), hasAnyMetadata)
    }

    private suspend fun collectRemovalRanges(
        transaction: ReadTransaction,
        nodeSubspace: Subspace,
        context: DirectoryContext,
        path: List<String>,
        ranges: MutableList<Range>,
    ) {
        val layer = transaction.get(nodeSubspace.pack(LAYER_KEY)).await()
        if (layer != null && layer.contentEquals(PARTITION_LAYER)) {
            validatePartitionLayout(transaction, dataPrefix(nodeSubspace, context), context, path)
            val nested = context.partition(dataPrefix(nodeSubspace, context), emptyList())
            val nestedSubdir = rootNode(nested).get(SUB_DIR_KEY)
            val children = transaction.collectRange(nestedSubdir.range().begin, nestedSubdir.range().end, 0, false).await()
            for (child in children.values) {
                collectRemovalRanges(transaction, nodeWithPrefix(child.value, nested), nested,
                    path + nestedSubdir.unpack(child.key).getString(0), ranges)
            }
            ranges += nested.nodeSubspace.range()
        }
        val subdir = nodeSubspace.get(SUB_DIR_KEY)
        val range = subdir.range()
        val children = transaction.collectRange(range.begin, range.end, 0, reverse = false, streamingMode = StreamingMode.WANT_ALL).await()
        for (kv in children.values) {
            val childPrefix = kv.value
            val childNode = nodeWithPrefix(childPrefix, context)
            collectRemovalRanges(transaction, childNode, context, path + subdir.unpack(kv.key).getString(0), ranges)
        }

        val prefix = dataPrefix(nodeSubspace, context)
        ranges += Range(prefix, prefix.nextKey())
        ranges += nodeSubspace.range()
    }

    private suspend fun parentPointer(transaction: ReadTransaction, path: List<String>, context: DirectoryContext): ByteArray {
        val parent = find(transaction, path.dropLast(1), context)
        return checkNotNull(parent.subspace).get(SUB_DIR_KEY).pack(path.last())
    }

    private fun dataPrefix(nodeSubspace: Subspace, context: DirectoryContext): ByteArray =
        context.nodeSubspace.unpack(nodeSubspace.getKey()).getBytes(0)

    private fun validateLayer(stored: ByteArray, requested: ByteArray, path: List<String>, context: DirectoryContext) {
        if (requested.isEmpty()) return
        if (!stored.contentEquals(requested)) {
            throw MismatchedLayerException(context.pathPrefix + path, stored, requested)
        }
    }

    private suspend fun verifyVersion(readTransaction: ReadTransaction, writeAccess: Boolean, context: DirectoryContext) {
        val missingVersionKey = checkVersion(readTransaction, writeAccess, context)
        if (writeAccess && missingVersionKey != null) {
            if (readTransaction !is Transaction) throw DirectoryVersionException("Directory layer not initialized")
            readTransaction.set(missingVersionKey, VERSION_BYTES)
        }
    }

    /** A missing version can be written once the caller validates its mutation. */
    private suspend fun checkVersion(readTransaction: ReadTransaction, writeAccess: Boolean, context: DirectoryContext): ByteArray? {
        val key = rootNode(context).pack(VERSION_KEY)
        val stored = readTransaction.get(key).await() ?: return key
        if (stored.size < VERSION_BYTES.size) throw DirectoryVersionException("Truncated directory layer version")
        fun component(offset: Int): Int = (0 until 4).fold(0) { value, index -> value or ((stored[offset + index].toInt() and 255) shl (index * 8)) }
        if (component(0) > 1) throw DirectoryVersionException("Directory layer major version is not supported")
        if (writeAccess && component(4) > 0) throw DirectoryVersionException("Directory layer minor version is read-only")
        return null
    }

    private suspend fun ensurePrefixEmpty(transaction: Transaction, prefix: ByteArray) {
        val range = Range(prefix, prefix.nextKey())
        val existing = transaction.collectRange(range.begin, range.end, 1, reverse = false).await()
        if (existing.values.isNotEmpty()) {
            throw DirectoryVersionException("Directory prefix not empty")
        }
    }

    private suspend fun isPrefixFree(transaction: Transaction, prefix: ByteArray, context: DirectoryContext): Boolean {
        if (prefix.isEmpty()) return false
        // prefix cannot overlap the directory metadata subspace
        if (prefix.startsWith(context.nodeSubspace.getKey())) return false

        val containingNode = nodeContainingKey(transaction, prefix, context)
        if (containingNode != null) return false
        val begin = context.nodeSubspace.pack(prefix)
        val end = context.nodeSubspace.pack(prefix.nextKey())
        val overlaps = transaction.collectRange(begin, end, 1, reverse = false).await()
        return overlaps.values.isEmpty()
    }

    private suspend fun nodeContainingKey(readTransaction: ReadTransaction, key: ByteArray, context: DirectoryContext): Subspace? {
        if (key.startsWith(context.nodeSubspace.getKey())) {
            return rootNode(context)
        }
        val range = Range(context.nodeSubspace.range().begin, context.nodeSubspace.pack(key).nextKey())
        val result = readTransaction.collectRange(range.begin, range.end, 1, reverse = true, streamingMode = StreamingMode.WANT_ALL).await()
        if (result.values.isNotEmpty()) {
            val prevPrefix = context.nodeSubspace.unpack(result.values[0].key).getBytes(0)
            if (key.startsWith(prevPrefix)) {
                return nodeWithPrefix(prevPrefix, context)
            }
        }
        return null
    }

    private fun rootNode(context: DirectoryContext): Subspace =
        nodeWithPrefix(context.nodeSubspace.getKey(), context)

    private fun buildDirectorySubspace(node: Node, context: DirectoryContext): DirectorySubspace {
        val prefix = dataPrefix(node.subspace!!, context)
        return if (node.layer.contentEquals(PARTITION_LAYER)) {
            PartitionDirectorySubspace(prefix, context.pathPrefix + node.path, node.layer, context)
        } else {
            DirectorySubspace(prefix, context.pathPrefix + node.path, node.layer, context)
        }
    }

    private fun ByteArray.startsWith(prefix: ByteArray): Boolean {
        if (size < prefix.size) return false
        for (i in prefix.indices) {
            if (this[i] != prefix[i]) return false
        }
        return true
    }
}
