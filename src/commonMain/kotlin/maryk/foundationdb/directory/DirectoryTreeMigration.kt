package maryk.foundationdb.directory

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import maryk.foundationdb.Database
import maryk.foundationdb.readSuspend
import maryk.foundationdb.runSuspend
import maryk.foundationdb.ByteArrayUtil
import maryk.foundationdb.KeyValue
import maryk.foundationdb.Range
import maryk.foundationdb.Transaction
import maryk.foundationdb.ReadTransaction
import maryk.foundationdb.subspace.Subspace
import maryk.foundationdb.tuple.Tuple

private const val INVENTORY_READ_CONCURRENCY = 16

/**
 * Offline copy into a separate directory layer/content namespace. Stop all source/destination writers.
 * Directory metadata is recreated through the destination layer, including partition boundaries;
 * metadata pointers are never copied as raw data. Source data is never deleted.
 * Inspect each path, review its Entry, then copy bounded batches in committed write transactions.
 * Process Entry.children recursively. Persist Progress.nextSuffix only AFTER its transaction commits.
 * Verify the destination tree before application cutover; retain the source for rollback.
 */
class DirectoryTreeMigration(source: Configuration, destination: Configuration) {
    /** Explicit configuration prevents accidental metadata/content namespace overlap. */
    class Configuration(nodeSubspace: Subspace, contentSubspace: Subspace, val layout: DirectoryLayout = DirectoryLayout.JAVA_CANONICAL) {
        internal val node = nodeSubspace.getKey().copyOf()
        internal val content = contentSubspace.getKey().copyOf()
        internal fun open(): Directory = DirectoryLayer.forLayout(layout, Subspace(node), Subspace(content))
    }
    private val source: Directory = source.open()
    private val destination: Directory = destination.open()
    private val sourceNode = source.node
    private val sourceLayout = source.layout
    private val destinationLayout = destination.layout
    private val destinationNode = destination.node
    private val sourceContent = source.content
    private val destinationContent = destination.content
    private val layerKey = "layer".encodeToByteArray()
    private val markerKey = destination.node + Tuple.from("foundationdb-multiplatform.offline-migration").pack()
    private val markerValue = Tuple.from(source.node, source.content, source.layout.name, destination.node, destination.content, destination.layout.name).pack()
    init {
        require(destination.layout != DirectoryLayout.LEGACY_NATIVE_FLAT_PARTITIONS) { "Flat legacy layout is a read-only migration source" }
        val prefixes = listOf(source.node, destination.node, destination.content) + listOf(source.content).filter { it.isNotEmpty() }
        require(source.node.isNotEmpty() && destination.node.isNotEmpty() && destination.content.isNotEmpty()) { "Metadata and destination content namespaces must be nonempty" }
        for (index in prefixes.indices) for (other in index + 1 until prefixes.size) {
            require(!ByteArrayUtil.startsWith(prefixes[index], prefixes[other]) && !ByteArrayUtil.startsWith(prefixes[other], prefixes[index])) { "All source/destination metadata/content namespaces must be disjoint" }
        }
    }
    class Entry internal constructor(
        internal val owner: DirectoryTreeMigration,
        path: List<String>,
        private val storedLayer: ByteArray,
        children: List<List<String>>,
        internal val prefix: ByteArray,
    ) {
        private val storedPath = path.toList()
        private val storedChildren = children.map { it.toList() }
        val path: List<String> get() = storedPath.toList()
        val children: List<List<String>> get() = storedChildren.map { it.toList() }
        val layer: ByteArray get() = storedLayer.copyOf()
        val isPartition: Boolean get() = storedLayer.contentEquals(DirectoryLayer.PARTITION_LAYER)
    }
    class Progress internal constructor(val copiedKeys: Int, suffix: ByteArray?, val complete: Boolean) {
        private val suffix = suffix?.copyOf()
        val nextSuffix: ByteArray? get() = suffix?.copyOf()
    }
    /** Validate the complete reviewed inventory before writing a persistent migration owner marker.
     * Destination namespaces must initially be empty. Replaying prepare with the same configuration
     * permits restart after committed batches; no source key is modified.
     */
    suspend fun prepare(transaction: Transaction, inventory: List<Entry>) {
        require(inventory.all { it.owner === this })
        val byPath = inventory.associateBy { it.path }
        require(byPath.size == inventory.size) { "Duplicate directory in inventory" }
        val pending = inspectRoots(transaction).toMutableList()
        val seen = mutableSetOf<List<String>>()
        while (pending.isNotEmpty()) {
            val path = pending.removeAt(pending.lastIndex)
            check(seen.add(path)) { "Invalid directory inventory" }
            val entry = byPath[path] ?: error("Inventory is incomplete; inspect every named directory and partition child")
            pending.addAll(entry.children)
        }
        check(seen.size == byPath.size) { "Inventory contains directories outside the source tree" }
        // All validation uses one read version and records read conflicts in this transaction.
        for (batch in byPath.values.chunked(INVENTORY_READ_CONCURRENCY)) {
            coroutineScope { batch.map { entry -> async { checkSourceEntry(transaction, entry) } }.awaitAll() }
        }
        val marker = transaction.get(markerKey).await()
        if (marker != null) { check(marker.contentEquals(markerValue)) { "Destination belongs to another migration" }; return }
        for (prefix in listOf(destinationNode, destinationContent)) {
            val range = Range.startsWith(prefix)
            check(transaction.getRange(range.begin, range.end, 1).asList().await().isEmpty()) { "Destination migration namespace must initially be empty" }
        }
        transaction.set(markerKey, markerValue)
    }
    /**
     * Offline runner for a complete, caller-reviewed inventory. Every copy batch commits separately;
     * return only after all destination entries and root names verify. Writers must remain stopped.
     * Rebuild the inventory and rerun after interruption: committed copies are replayed safely from
     * the beginning. Use [copyBatch] directly when durable per-entry cursors are needed instead.
     * The source is retained; changing application configuration remains an explicit cutover step.
     */
    suspend fun copyAndVerify(database: Database, inventory: List<Entry>, keyLimit: Int = 100, byteLimit: Int = 1_000_000) {
        require(keyLimit in 1..1000 && byteLimit in 1..4_000_000)
        require(destinationLayout == DirectoryLayout.JAVA_CANONICAL) { "Runner requires a canonical destination" }
        val reviewed = inventory.sortedBy { it.path.size }
        database.runSuspend { prepare(it, reviewed) }
        for (entry in reviewed) {
            var suffix: ByteArray? = null
            do {
                val progress = database.runSuspend { copyBatch(it, entry, suffix, keyLimit, byteLimit) }
                suffix = progress.nextSuffix
            } while (!progress.complete)
        }
        for (entry in reviewed) {
            var suffix: ByteArray? = null
            do {
                val progress = database.readSuspend { verifyBatch(it, entry, suffix, keyLimit) }
                suffix = progress.nextSuffix
            } while (!progress.complete)
        }
        database.readSuspend { verifyRoots(it) }
    }

    private suspend fun checkPrepared(transaction: ReadTransaction) {
        check(transaction.get(markerKey).await()?.contentEquals(markerValue) == true) { "Prepare the complete reviewed inventory before copying" }
    }
    suspend fun inspectRoots(transaction: ReadTransaction): List<List<String>> = source.list(transaction).await().map { listOf(it) }
    suspend fun verifyRoots(transaction: ReadTransaction) {
        check(source.list(transaction).await().sorted() == destination.list(transaction).await().sorted()) { "Root directory list mismatch" }
    }
    suspend fun inspect(transaction: ReadTransaction, path: List<String>): Entry {
        val requestedPath = path.toList()
        require(requestedPath.isNotEmpty()) { "Inspect named directories under the source root" }
        val directory = source.open(transaction, requestedPath).await()
        val partition = directory.layer.contentEquals(DirectoryLayer.PARTITION_LAYER)
        val prefix = findMetadataNode(transaction, requestedPath, sourceNode, sourceLayout).prefix
        if (!partition) check(prefix.contentEquals(directory.getKey())) { "Directory metadata/prefix mismatch" }
        check(ByteArrayUtil.startsWith(prefix, sourceContent)) { "Source directory escapes configured content namespace" }
        for (target in listOf(destinationNode, destinationContent)) {
            check(!ByteArrayUtil.startsWith(prefix, target) && !ByteArrayUtil.startsWith(target, prefix)) { "Destination overlaps an allocated source directory/partition" }
        }
        val children = source.list(transaction, requestedPath).await().map { requestedPath + it }
        return Entry(this, requestedPath, directory.layer.copyOf(), children, prefix.copyOf())
    }

    private class MetadataNode(val nodes: Subspace, val prefix: ByteArray) {
        val subspace = nodes.get(prefix)
    }

    private fun metadataRoot(nodes: Subspace) = MetadataNode(nodes, nodes.getKey())

    private fun partitionMetadataRoot(partition: MetadataNode, layout: DirectoryLayout): MetadataNode = when (layout) {
        DirectoryLayout.JAVA_CANONICAL -> metadataRoot(Subspace(partition.prefix + byteArrayOf(0xfe.toByte())))
        DirectoryLayout.LEGACY_NATIVE -> metadataRoot(partition.subspace)
        DirectoryLayout.LEGACY_NATIVE_FLAT_PARTITIONS -> partition
    }

    private suspend fun findMetadataNode(
        transaction: ReadTransaction, path: List<String>, nodePrefix: ByteArray, layout: DirectoryLayout,
    ): MetadataNode {
        var current = metadataRoot(Subspace(nodePrefix))
        for (index in path.indices) {
            val prefix = transaction.get(current.subspace.get(0).pack(path[index])).await() ?: error("Directory pointer disappeared")
            current = MetadataNode(current.nodes, prefix)
            if (index < path.lastIndex && isPartition(transaction, current)) {
                current = partitionMetadataRoot(current, layout)
            }
        }
        return current
    }

    private suspend fun isPartition(transaction: ReadTransaction, node: MetadataNode): Boolean =
        transaction.get(node.subspace.pack(layerKey)).await()?.contentEquals(DirectoryLayer.PARTITION_LAYER) == true

    private suspend fun checkSourceEntry(transaction: ReadTransaction, entry: Entry) {
        val directory = source.open(transaction, entry.path).await()
        check(directory.layer.contentEquals(entry.layer)) { "Source layer changed since inspection" }
        val children = source.list(transaction, entry.path).await()
        check(children.toSet() == entry.children.map { it.last() }.toSet()) { "Source children changed since inspection" }
        val partition = if (entry.isPartition) findMetadataNode(transaction, entry.path, sourceNode, sourceLayout) else null
        check((partition?.prefix ?: directory.getKey()).contentEquals(entry.prefix)) { "Source prefix changed since inspection" }
        if (partition != null) requireNoPartitionRootData(transaction, entry, partition, sourceLayout)
    }

    /** Older bindings allowed some keys to be packed directly under a partition root.
     * Their direct data has no canonical directory destination. Fail closed, but
     * skip canonical metadata and data owned by known descendants, including manual prefixes.
     * Work is bounded by directory namespaces rather than the number of records.
     */
    private suspend fun requireNoPartitionRootData(
        transaction: ReadTransaction, entry: Entry, partition: MetadataNode, layout: DirectoryLayout,
    ) {
        val prefix = partition.prefix
        val root = partitionMetadataRoot(partition, layout)
        val ownedPrefixes = mutableListOf<ByteArray>()
        if (layout == DirectoryLayout.JAVA_CANONICAL) ownedPrefixes += root.nodes.getKey()
        val pending = ArrayDeque<MetadataNode>().apply { add(root) }
        val visited = mutableSetOf<Subspace>()
        while (pending.isNotEmpty()) {
            val parents = List(minOf(pending.size, INVENTORY_READ_CONCURRENCY)) {
                pending.removeLast().also { parent ->
                    check(visited.add(parent.subspace)) { "Partition /${entry.path.joinToString("/")} has repeated directory metadata" }
                }
            }
            val children = coroutineScope {
                parents.map { parent -> async {
                    transaction.getRange(parent.subspace.get(0).range()).asList().await().map { MetadataNode(parent.nodes, it.value) }
                } }.awaitAll().flatten()
            }
            for (batch in children.chunked(INVENTORY_READ_CONCURRENCY)) {
                val nested = coroutineScope { batch.map { child -> async { isPartition(transaction, child) } }.awaitAll() }
                for ((index, child) in batch.withIndex()) {
                    if (ByteArrayUtil.startsWith(child.prefix, prefix)) ownedPrefixes += child.prefix
                    // Ordinary directories allocate independent prefixes for their children.
                    // A canonical nested partition owns its entire raw prefix.
                    if (!nested[index]) pending.add(child)
                    else if (layout != DirectoryLayout.JAVA_CANONICAL) pending.add(partitionMetadataRoot(child, layout))
                }
            }
        }
        val end = Range.startsWith(prefix).end
        var begin = prefix
        val gaps = mutableListOf<Range>()
        for (owned in ownedPrefixes.sortedWith(ByteArrayUtil.comparator())) {
            if (ByteArrayUtil.compareUnsigned(begin, owned) < 0) gaps += Range(begin, owned)
            val ownedEnd = Range.startsWith(owned).end
            if (ByteArrayUtil.compareUnsigned(begin, ownedEnd) < 0) begin = ownedEnd
        }
        if (ByteArrayUtil.compareUnsigned(begin, end) < 0) gaps += Range(begin, end)
        for (batch in gaps.chunked(INVENTORY_READ_CONCURRENCY)) {
            coroutineScope {
                batch.map { gap -> async {
                    check(transaction.getRange(gap, 1).asList().await().isEmpty()) {
                        "Partition /${entry.path.joinToString("/")} contains direct user data; " +
                            "move it into an ordinary directory before migrating this tree"
                    }
                } }.awaitAll()
            }
        }
    }

    suspend fun copyBatch(transaction: Transaction, entry: Entry, afterSuffix: ByteArray? = null, keyLimit: Int = 100, byteLimit: Int = 1_000_000): Progress {
        require(entry.owner === this)
        require(keyLimit in 1..1000 && byteLimit in 1..4_000_000)
        val cursor = afterSuffix?.copyOf()
        checkPrepared(transaction)
        checkSourceEntry(transaction, entry)
        val target = destination.createOrOpen(transaction, entry.path, entry.layer).await()
        check(target.layer.contentEquals(entry.layer)) { "Destination layer differs from inspected source" }
        if (entry.isPartition) return Progress(0, null, true)
        val targetPrefix = target.getKey()
        check(ByteArrayUtil.startsWith(targetPrefix, destinationContent)) { "Destination directory escapes configured content namespace" }
        val prefix = entry.prefix
        val begin = if (cursor == null) prefix else prefix + cursor + byteArrayOf(0)
        val iterator = transaction.getRange(begin, Range.startsWith(prefix).end, keyLimit + 1).iterator()
        val rows = mutableListOf<KeyValue>()
        var bytes = 0L
        var more = false
        try {
            while (iterator.onHasNext().await()) {
                if (rows.size == keyLimit) {
                    more = true
                    break
                }
                val row = iterator.next()
                val targetKeySize = targetPrefix.size.toLong() + row.key.size - prefix.size
                val cost = row.key.size + row.value.size + targetKeySize
                if (bytes + cost > byteLimit) {
                    require(rows.isNotEmpty()) { "Single key exceeds migration byte limit" }
                    more = true
                    break
                }
                rows += row
                bytes += cost
            }
        } finally { iterator.cancel() }
        val targets = rows.map { targetPrefix + it.key.copyOfRange(prefix.size, it.key.size) }
        for (index in rows.indices) {
            val existing = transaction.get(targets[index]).await()
            check(existing == null || existing.contentEquals(rows[index].value)) { "Destination data collision" }
        }
        for (index in rows.indices) transaction.set(targets[index], rows[index].value)
        return Progress(rows.size, rows.lastOrNull()?.key?.let { it.copyOfRange(prefix.size, it.size) } ?: cursor, !more)
    }
    /** Compare named directory bytes; partition namespaces must contain only metadata/child data. */
    suspend fun verifyBatch(transaction: ReadTransaction, entry: Entry, afterSuffix: ByteArray? = null, keyLimit: Int = 100): Progress {
        require(entry.owner === this && keyLimit in 1..1000)
        val cursor = afterSuffix?.copyOf()
        checkPrepared(transaction)
        checkSourceEntry(transaction, entry)
        val to = destination.open(transaction, entry.path).await()
        check(to.layer.contentEquals(entry.layer)) { "Layer mismatch" }
        check(destination.list(transaction, entry.path).await().toSet() == entry.children.map { it.last() }.toSet()) { "Child directory mismatch" }
        if (entry.isPartition) {
            val target = findMetadataNode(transaction, entry.path, destinationNode, destinationLayout)
            check(ByteArrayUtil.startsWith(target.prefix, destinationContent)) { "Destination escapes configured namespace" }
            requireNoPartitionRootData(transaction, entry, target, destinationLayout)
            return Progress(0, null, true)
        }
        val sourcePrefix = entry.prefix
        val targetPrefix = to.getKey()
        check(ByteArrayUtil.startsWith(targetPrefix, destinationContent)) { "Destination escapes configured namespace" }
        val sourceRows = transaction.getRange(if (cursor == null) sourcePrefix else sourcePrefix + cursor + byteArrayOf(0), Range.startsWith(sourcePrefix).end, keyLimit + 1).asList().await()
        val targetRows = transaction.getRange(if (cursor == null) targetPrefix else targetPrefix + cursor + byteArrayOf(0), Range.startsWith(targetPrefix).end, keyLimit + 1).asList().await()
        check(sourceRows.size == targetRows.size) { "Key count mismatch" }
        for (index in sourceRows.indices) {
            check(sourceRows[index].key.copyOfRange(sourcePrefix.size, sourceRows[index].key.size).contentEquals(targetRows[index].key.copyOfRange(targetPrefix.size, targetRows[index].key.size)) && sourceRows[index].value.contentEquals(targetRows[index].value)) { "Key/value mismatch" }
        }
        val compared = sourceRows.take(keyLimit)
        return Progress(compared.size, compared.lastOrNull()?.key?.let { it.copyOfRange(sourcePrefix.size, it.size) } ?: cursor, sourceRows.size <= keyLimit)
    }
}
