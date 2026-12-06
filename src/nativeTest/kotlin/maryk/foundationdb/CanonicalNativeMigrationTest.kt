package maryk.foundationdb

import maryk.foundationdb.directory.DirectoryLayer
import maryk.foundationdb.directory.DirectoryLayout
import maryk.foundationdb.directory.DirectoryTreeMigration
import maryk.foundationdb.directory.DirectoryMigrationRequiredException
import maryk.foundationdb.directory.DirectoryVersionException
import maryk.foundationdb.directory.NoSuchDirectoryException
import maryk.foundationdb.subspace.Subspace
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class CanonicalNativeMigrationTest {
    private class Fixture(val harness: FoundationDbTestHarness, val layout: DirectoryLayout) {
        val nodes = Subspace(harness.prefixBytes("${layout.name}-nodes"))
        val content = Subspace(harness.prefixBytes("${layout.name}-content"))
        val targetNodes = Subspace(harness.prefixBytes("${layout.name}-target-nodes"))
        val targetContent = Subspace(harness.prefixBytes("${layout.name}-target-content"))
        val canonical = DirectoryLayer(nodes, content)
        val target = DirectoryLayer(targetNodes, targetContent)
        val partitionPath = listOf("partition")
        val childPath = partitionPath + "child"
        lateinit var oldKey: ByteArray

        suspend fun create() {
            val writer = if (layout == DirectoryLayout.LEGACY_NATIVE_FLAT_PARTITIONS) canonical
                else DirectoryLayer.forLayout(layout, nodes, content)
            val parent = writer.create(harness.database, partitionPath,
                if (layout == DirectoryLayout.LEGACY_NATIVE_FLAT_PARTITIONS) byteArrayOf() else DirectoryLayer.PARTITION_LAYER).await()
            val child = writer.create(harness.database, childPath).await()
            oldKey = child.pack("record")
            harness.database.run { transaction ->
                transaction.set(oldKey, byteArrayOf(1, 2, 3))
                if (layout == DirectoryLayout.LEGACY_NATIVE_FLAT_PARTITIONS) {
                    transaction.set(nodes.get(parent.getKey()).pack("layer".encodeToByteArray()), DirectoryLayer.PARTITION_LAYER)
                }
            }
        }

        fun migration() = DirectoryTreeMigration(
            DirectoryTreeMigration.Configuration(nodes, content, layout),
            DirectoryTreeMigration.Configuration(targetNodes, targetContent),
        )
    }

    @Test
    fun canonicalAccessRejectsLegacyPartitionsIncludingExistenceChecks() = FoundationDbTestHarness().runAndReset {
        for (layout in listOf(DirectoryLayout.LEGACY_NATIVE, DirectoryLayout.LEGACY_NATIVE_FLAT_PARTITIONS)) {
            val fixture = Fixture(this, layout)
            fixture.create()
            val error = assertFailsWith<DirectoryMigrationRequiredException> { fixture.canonical.exists(database, fixture.partitionPath).await() }
            assertEquals(fixture.partitionPath, error.path)
            assertEquals(layout, error.detectedLayout)
            assertFailsWith<DirectoryMigrationRequiredException> { fixture.canonical.open(database, fixture.partitionPath).await() }
            assertFailsWith<DirectoryMigrationRequiredException> { fixture.canonical.createOrOpen(database, fixture.childPath).await() }
            assertFailsWith<DirectoryMigrationRequiredException> { fixture.canonical.list(database, fixture.partitionPath).await() }
            assertFailsWith<DirectoryMigrationRequiredException> { fixture.canonical.create(database, fixture.partitionPath + "new").await() }
            assertFailsWith<DirectoryMigrationRequiredException> { fixture.canonical.remove(database, fixture.partitionPath).await() }
            assertFailsWith<DirectoryMigrationRequiredException> { fixture.canonical.move(database, fixture.partitionPath, listOf("moved")).await() }
            assertContentEquals(byteArrayOf(1, 2, 3), database.readSuspend { it.get(fixture.oldKey).await() })
        }
    }

    @Test
    fun canonicalRemovalRejectsNestedLegacyPartitionBeforeClearingSiblings() = FoundationDbTestHarness().runAndReset {
        val nodes = Subspace(prefixBytes("nodes"))
        val content = Subspace(prefixBytes("content"))
        val canonical = DirectoryLayer(nodes, content)
        val legacy = DirectoryLayer.forLayout(DirectoryLayout.LEGACY_NATIVE, nodes, content)
        val root = listOf("root")
        val sibling = legacy.create(database, root + "a-sibling").await()
        val partitionPath = root + "z-partition"
        legacy.create(database, partitionPath, DirectoryLayer.PARTITION_LAYER).await()
        val child = legacy.create(database, partitionPath + "child").await()
        val siblingKey = sibling.pack("data")
        val childKey = child.pack("data")
        database.run { transaction ->
            transaction.set(siblingKey, byteArrayOf(1))
            transaction.set(childKey, byteArrayOf(2))
        }

        val transaction = database.createTransaction()
        try {
            val failure = assertFailsWith<DirectoryMigrationRequiredException> { canonical.remove(transaction, root).await() }
            assertEquals(partitionPath, failure.path)
            transaction.commit().await()
        } finally { transaction.close() }

        assertContentEquals(byteArrayOf(1), database.readSuspend { it.get(siblingKey).await() })
        assertContentEquals(byteArrayOf(2), database.readSuspend { it.get(childKey).await() })
        assertEquals(listOf("a-sibling", "z-partition"), legacy.list(database, root).await())
    }

    @Test
    fun missingMoveSourceLeavesUninitializedMetadataUntouched() = FoundationDbTestHarness().runAndReset {
        val nodes = Subspace(prefixBytes("nodes"))
        val directory = DirectoryLayer(nodes, Subspace(prefixBytes("content")))
        val version = nodes.get(nodes.getKey()).pack("version".encodeToByteArray())
        val otherKey = key("other")

        database.runSuspend { transaction ->
            val failure = assertFailsWith<NoSuchDirectoryException> {
                directory.move(transaction, listOf("missing"), listOf("destination")).await()
            }
            assertEquals(listOf("missing"), failure.path)
            transaction.set(otherKey, byteArrayOf(1))
        }

        database.readSuspend { transaction ->
            assertNull(transaction.get(version).await())
            assertContentEquals(byteArrayOf(1), transaction.get(otherKey).await())
        }
    }

    @Test
    fun createOrOpenRequiresTheExistingPartitionToBeWritable() = FoundationDbTestHarness().runAndReset {
        val nodes = Subspace(prefixBytes("partition-nodes"))
        val content = Subspace(prefixBytes("partition-content"))
        val directory = DirectoryLayer.from(nodes, content, allowManualPrefixes = true)
        val partitionPath = listOf("partition")
        val childPath = partitionPath + "existing"
        val partitionPrefix = content.pack("manual-partition")
        directory.create(database, partitionPath, DirectoryLayer.PARTITION_LAYER, partitionPrefix).await()
        directory.create(database, childPath).await()

        val partitionNodes = Subspace(partitionPrefix + byteArrayOf(0xfe.toByte()))
        val version = partitionNodes.get(partitionNodes.getKey()).pack("version".encodeToByteArray())
        database.run { it.set(version, byteArrayOf(1, 0, 0, 0, 1, 0, 0, 0, 0, 0, 0, 0)) }

        assertEquals(childPath, directory.open(database, childPath).await().path)
        assertFailsWith<DirectoryVersionException> { directory.createOrOpen(database, childPath).await() }
    }

    @Test
    fun offlineRunnerMigratesBothLegacyLayoutsAndReplaysCommittedCopies() = FoundationDbTestHarness().runAndReset {
        for (layout in listOf(DirectoryLayout.LEGACY_NATIVE, DirectoryLayout.LEGACY_NATIVE_FLAT_PARTITIONS)) {
            val fixture = Fixture(this, layout)
            fixture.create()
            suspend fun inventory(migration: DirectoryTreeMigration): List<DirectoryTreeMigration.Entry> {
                val parent = database.readSuspend { migration.inspect(it, fixture.partitionPath) }
                return listOf(parent) + parent.children.map { path -> database.readSuspend { migration.inspect(it, path) } }
            }
            val migration = fixture.migration()
            val reviewed = inventory(migration)
            database.runSuspend { migration.prepare(it, reviewed) }
            database.runSuspend { migration.copyBatch(it, reviewed.first(), keyLimit = 1) }
            migration.copyAndVerify(database, reviewed, keyLimit = 1)
            // Recreate the runner/inventory after an uncertain completion; replay is safe.
            val restarted = fixture.migration()
            restarted.copyAndVerify(database, inventory(restarted), keyLimit = 1)
            val copied = fixture.target.open(database, fixture.childPath).await()
            assertContentEquals(byteArrayOf(1, 2, 3), database.readSuspend { it.get(copied.pack("record")).await() })
            assertContentEquals(byteArrayOf(1, 2, 3), database.readSuspend { it.get(fixture.oldKey).await() })
            assertEquals(listOf("child"), fixture.target.list(database, fixture.partitionPath).await())
            // Cutover uses ordinary canonical APIs, including writes.
            fixture.target.create(database, fixture.partitionPath + "new").await()
            // The old source cannot silently become the application's canonical tree.
            assertFailsWith<DirectoryMigrationRequiredException> { fixture.canonical.open(database, fixture.childPath).await() }
        }
    }
}
