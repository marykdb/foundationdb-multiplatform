package maryk.foundationdb.directory

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.test.assertNotNull
import kotlin.test.assertFalse
import maryk.foundationdb.FoundationDbTestHarness
import maryk.foundationdb.runSuspend
import maryk.foundationdb.testDirectoryOrNull
import maryk.foundationdb.readSuspend
import maryk.foundationdb.tuple.Tuple
import maryk.foundationdb.tuple.Versionstamp
import maryk.foundationdb.subspace.Subspace

class DirectoryPartitionInteropTest {
    private val harness = FoundationDbTestHarness()

    @Test
    fun nestedDirectoryLayerReportsThePartitionPath() = harness.runAndReset {
        val layer = DirectoryLayer(Subspace(prefixBytes("partition-nodes")), Subspace(prefixBytes("partition-data")))
        val path = listOf("outer", "partition")
        val partition = layer.create(database, path, DirectoryLayer.PARTITION_LAYER).await()
        val child = partition.createOrOpen(database, listOf("child")).await()
        assertEquals(path, partition.getDirectoryLayer().path)
        assertEquals(path, child.getDirectoryLayer().path)
    }

    @Test
    fun openingAPartitionRootRejectsBothContextOverloads() = harness.runAndReset {
        val layer = DirectoryLayer(Subspace(prefixBytes("partition-nodes")), Subspace(prefixBytes("partition-data")))
        val path = listOf("outer", "partition")
        val partition = layer.create(database, path, DirectoryLayer.PARTITION_LAYER).await()

        database.runSuspend { transaction ->
            assertFails { partition.open(transaction, emptyList()).await() }
            assertFails { partition.createOrOpen(transaction, emptyList()).await() }
        }
        assertFails { partition.open(database, emptyList()).await() }
        assertFails { partition.createOrOpen(database, emptyList()).await() }
        assertFails { partition.create(database, emptyList()).await() }
        assertTrue(partition.exists(database).await())
    }

    @Test
    fun partitionRootRejectsVersionstampPacking() = harness.runAndReset {
        val layer = DirectoryLayer(Subspace(prefixBytes("partition-nodes")), Subspace(prefixBytes("partition-data")))
        val partition = layer.create(database, listOf("partition"), DirectoryLayer.PARTITION_LAYER).await()
        val child = partition.create(database, listOf("child")).await()
        val tuple = Tuple.from("row", Versionstamp.incomplete())

        assertFailsWith<UnsupportedOperationException> { partition.packWithVersionstamp(tuple) }
        assertTrue(child.packWithVersionstamp(tuple).contentEquals(tuple.packWithVersionstamp(child.getKey())))
    }

    @Test
    fun partitionErrorsReportAbsoluteDirectoryPaths() = harness.runAndReset {
        val layer = DirectoryLayer(Subspace(prefixBytes("partition-nodes")), Subspace(prefixBytes("partition-data")))
        val path = listOf("outer", "partition")
        val partition = layer.create(database, path, DirectoryLayer.PARTITION_LAYER).await()
        val nested = partition.getDirectoryLayer()
        val child = nested.create(database, listOf("child"), byteArrayOf(1)).await()
        val missing = listOf("missing")

        assertEquals(child.path + missing, assertFailsWith<NoSuchDirectoryException> { child.open(database, missing).await() }.path)
        assertEquals(path + missing, assertFailsWith<NoSuchDirectoryException> { nested.list(database, missing).await() }.path)
        assertEquals(path + missing, assertFailsWith<NoSuchDirectoryException> { nested.remove(database, missing).await() }.path)
        val mismatch = assertFailsWith<MismatchedLayerException> { layer.open(database, path + "child", byteArrayOf(2)).await() }
        assertEquals(path + "child", mismatch.path)
        val duplicate = assertFailsWith<DirectoryAlreadyExistsException> { nested.create(database, listOf("child"), byteArrayOf(2)).await() }
        assertEquals(path + "child", duplicate.path)
        val move = assertFailsWith<DirectoryMoveException> { nested.move(database, listOf("child"), listOf("child", "descendant")).await() }
        assertEquals(path + "child", move.sourcePath)
        assertEquals(path + "child" + "descendant", move.destPath)
    }

    @Test
    fun movingToAnOccupiedPathAcrossPartitionsRejectsThePartitionBoundary() = harness.runAndReset {
        val layer = DirectoryLayer(Subspace(prefixBytes("partition-nodes")), Subspace(prefixBytes("partition-data")))
        val source = listOf("source")
        val partition = listOf("partition")
        val destination = partition + "child"
        val original = layer.create(database, source).await()
        layer.create(database, partition, DirectoryLayer.PARTITION_LAYER).await()
        val occupied = layer.create(database, destination).await()

        val rejected = assertFailsWith<DirectoryMoveException> { original.moveTo(database, destination).await() }
        assertEquals(source, rejected.sourcePath)
        assertEquals(destination, rejected.destPath)
        assertEquals(original, layer.open(database, source).await())
        assertEquals(occupied, layer.open(database, destination).await())

        val renamed = partition + "renamed"
        val moved = layer.move(database, destination, renamed).await()
        assertEquals(renamed, moved.path)
        assertTrue(occupied.getKey().contentEquals(moved.getKey()))
        assertFalse(layer.exists(database, destination).await())
    }

    @Test
    fun partitionCreatesNestedDirectoryLayerMetadata() = harness.runAndReset {
        val directoryRoot = DirectoryLayer.getDefault().testDirectoryOrNull() ?: return@runAndReset
        val partition = directoryRoot.createOrOpen(database, listOf(namespace, "partition"), "partition".encodeToByteArray()).await()

        // create a child directory inside the partition
        val child = database.runSuspend { txn -> partition.createOrOpen(txn, listOf("child")).await() }
        assertTrue(child.pack().isNotEmpty())

        // Metadata for the child should live under the partition's node subspace (0xFE || partitionPrefix)
        val partitionPrefix = kotlin.runCatching { partition.testRawPrefix() }.getOrNull() ?: return@runAndReset
        val nodeSubspace = Subspace(byteArrayOf(0xFE.toByte())).get(partitionPrefix)
        val rootNode = nodeSubspace.get(nodeSubspace.getKey())
        val subdirMap = rootNode.get(0)
        val childEntry = database.readSuspend { rt -> rt.get(subdirMap.pack("child")).await() }
        assertNotNull(childEntry)
        assertFalse(childEntry.contentEquals(Tuple.from(namespace, "partition", "child").pack()))
    }

    @Test
    fun partitionChildPointerLivesInsidePartitionNodeSubspace() = harness.runAndReset {
        val directoryRoot = DirectoryLayer.getDefault().testDirectoryOrNull() ?: return@runAndReset
        val partition = directoryRoot.createOrOpen(database, listOf(namespace, "partition"), "partition".encodeToByteArray()).await()
        val child = database.runSuspend { txn -> partition.createOrOpen(txn, listOf("child")).await() }
        assertTrue(child.pack().isNotEmpty())

        val partitionPrefix = kotlin.runCatching { partition.testRawPrefix() }.getOrNull() ?: return@runAndReset
        val nodeSubspace = Subspace(byteArrayOf(0xFE.toByte())).get(partitionPrefix)
        val rootNode = nodeSubspace.get(nodeSubspace.getKey())
        val subdirMap = rootNode.get(0)

        val childPointer = database.readSuspend { rt -> rt.get(subdirMap.pack("child")).await() }
        assertNotNull(childPointer, "child pointer must be stored inside partition's node subspace")
    }
}
