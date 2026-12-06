package maryk.foundationdb

import maryk.foundationdb.directory.DirectoryLayer
import maryk.foundationdb.directory.DirectoryTreeMigration
import maryk.foundationdb.subspace.Subspace
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DirectoryMigrationRunnerTest {
    @Test
    fun batchCanCheckpointBeforeAnOversizedNextRow() = FoundationDbTestHarness().runAndReset {
        val sourceNodes = Subspace(prefixBytes("source-nodes"))
        val sourceData = Subspace(prefixBytes("source-data"))
        val targetNodes = Subspace(prefixBytes("target-nodes"))
        val targetData = Subspace(prefixBytes("target-data"))
        val source = DirectoryLayer(sourceNodes, sourceData)
        val path = listOf("reports")
        val reports = source.create(database, path).await()
        val oversized = ByteArray(1500) { 8 }
        database.run { transaction ->
            transaction.set(reports.pack("a"), byteArrayOf(1))
            transaction.set(reports.pack("b"), oversized)
        }
        val migration = DirectoryTreeMigration(
            DirectoryTreeMigration.Configuration(sourceNodes, sourceData),
            DirectoryTreeMigration.Configuration(targetNodes, targetData),
        )
        val entry = database.readSuspend { migration.inspect(it, path) }
        database.runSuspend { migration.prepare(it, listOf(entry)) }

        val first = database.runSuspend { migration.copyBatch(it, entry, keyLimit = 1, byteLimit = 512) }
        assertEquals(1, first.copiedKeys)
        assertFalse(first.complete)
        assertFailsWith<IllegalArgumentException> {
            database.runSuspend { migration.copyBatch(it, entry, first.nextSuffix, byteLimit = 512) }
        }
        val second = database.runSuspend { migration.copyBatch(it, entry, first.nextSuffix, byteLimit = 4096) }
        assertEquals(1, second.copiedKeys)
        assertTrue(second.complete)
        assertTrue(database.readSuspend { migration.verifyBatch(it, entry).complete })
    }

    @Test
    fun preparationRejectsAnInventoryWhoseChildrenChangedBeforeReview() = FoundationDbTestHarness().runAndReset {
        val sourceNodes = Subspace(prefixBytes("source-nodes"))
        val sourceData = Subspace(prefixBytes("source-data"))
        val targetNodes = Subspace(prefixBytes("target-nodes"))
        val targetData = Subspace(prefixBytes("target-data"))
        val source = DirectoryLayer(sourceNodes, sourceData)
        val parent = listOf("parent")
        source.create(database, parent).await()
        val migration = DirectoryTreeMigration(
            DirectoryTreeMigration.Configuration(sourceNodes, sourceData),
            DirectoryTreeMigration.Configuration(targetNodes, targetData),
        )
        val reviewed = database.readSuspend { migration.inspect(it, parent) }
        source.create(database, parent + "new-child").await()

        assertFailsWith<IllegalStateException> { database.runSuspend { migration.prepare(it, listOf(reviewed)) } }
        assertEquals(0, database.readSuspend { it.getRange(Range.startsWith(targetNodes.getKey())).asList().await().size })
    }

    @Test
    fun preparationRejectsAnInventoryWhoseDirectoryWasReplaced() = FoundationDbTestHarness().runAndReset {
        val sourceNodes = Subspace(prefixBytes("source-nodes"))
        val sourceData = Subspace(prefixBytes("source-data"))
        val targetNodes = Subspace(prefixBytes("target-nodes"))
        val targetData = Subspace(prefixBytes("target-data"))
        val source = DirectoryLayer(sourceNodes, sourceData, allowManualPrefixes = true)
        val path = listOf("reports")
        val layer = "reports-layer".encodeToByteArray()
        source.create(database, path, layer, sourceData.pack("before")).await()
        val migration = DirectoryTreeMigration(
            DirectoryTreeMigration.Configuration(sourceNodes, sourceData),
            DirectoryTreeMigration.Configuration(targetNodes, targetData),
        )
        val reviewed = database.readSuspend { migration.inspect(it, path) }
        source.remove(database, path).await()
        source.create(database, path, layer, sourceData.pack("after")).await()

        assertFailsWith<IllegalStateException> { database.runSuspend { migration.prepare(it, listOf(reviewed)) } }
        assertEquals(0, database.readSuspend { it.getRange(Range.startsWith(targetNodes.getKey())).asList().await().size })
    }

    @Test
    fun inventoryReadsConflictWithDirectoryChangesBeforePreparationCommits() = FoundationDbTestHarness().runAndReset {
        val sourceNodes = Subspace(prefixBytes("source-nodes"))
        val sourceData = Subspace(prefixBytes("source-data"))
        val targetNodes = Subspace(prefixBytes("target-nodes"))
        val targetData = Subspace(prefixBytes("target-data"))
        val source = DirectoryLayer(sourceNodes, sourceData)
        val parent = listOf("reports")
        val child = parent + "archived"
        source.create(database, child).await()
        val migration = DirectoryTreeMigration(
            DirectoryTreeMigration.Configuration(sourceNodes, sourceData),
            DirectoryTreeMigration.Configuration(targetNodes, targetData),
        )
        val entries = listOf(parent, child).map { path -> database.readSuspend { migration.inspect(it, path) } }
        val preparation = database.createTransaction()
        try {
            migration.prepare(preparation, entries)
            source.remove(database, child).await()

            val failure = assertFailsWith<FDBException> { preparation.commit().await() }
            assertEquals(1020, failure.getCode())
        } finally {
            preparation.close()
        }
        assertTrue(database.readSuspend { it.getRange(Range.startsWith(targetNodes.getKey())).asList().await().isEmpty() })
    }

    @Test
    fun verificationAcceptsPartitionDescendantsAndRejectsDirectRootData() = FoundationDbTestHarness().runAndReset {
        val sourceNodes = Subspace(prefixBytes("source-nodes"))
        val sourceData = Subspace(prefixBytes("source-data"))
        val targetNodes = Subspace(prefixBytes("target-nodes"))
        val targetData = Subspace(prefixBytes("target-data"))
        val source = DirectoryLayer(sourceNodes, sourceData)
        val target = DirectoryLayer(targetNodes, targetData)
        val path = listOf("partition")
        val parent = path + "reports"
        val child = parent + "archived"
        source.create(database, path, DirectoryLayer.PARTITION_LAYER).await()
        val archived = source.create(database, child).await()
        database.run { it.set(archived.pack(), byteArrayOf(7)) }
        val migration = DirectoryTreeMigration(
            DirectoryTreeMigration.Configuration(sourceNodes, sourceData),
            DirectoryTreeMigration.Configuration(targetNodes, targetData),
        )
        val entries = listOf(path, parent, child).map { inspected -> database.readSuspend { migration.inspect(it, inspected) } }
        migration.copyAndVerify(database, entries)
        val copied = target.open(database, child).await()
        assertContentEquals(byteArrayOf(7), database.readSuspend { it.get(copied.pack()).await() })

        val pointer = targetNodes.get(targetNodes.getKey()).get(0).pack(path.single())
        val targetPartitionPrefix = database.readSuspend { checkNotNull(it.get(pointer).await()) }
        database.run { it.set(targetPartitionPrefix, byteArrayOf(1)) }

        assertFailsWith<IllegalStateException> { database.readSuspend { migration.verifyBatch(it, entries.first()) } }
    }

    @Test
    fun runnerOrdersReviewedEntriesAndReplaysAfterAnAbandonedBatch() = FoundationDbTestHarness().runAndReset {
        val sourceNodes = Subspace(prefixBytes("runner-source-nodes"))
        val sourceData = Subspace(prefixBytes("runner-source-data"))
        val targetNodes = Subspace(prefixBytes("runner-target-nodes"))
        val targetData = Subspace(prefixBytes("runner-target-data"))
        val source = DirectoryLayer(sourceNodes, sourceData)
        val target = DirectoryLayer(targetNodes, targetData)
        source.create(database, listOf("p"), DirectoryLayer.PARTITION_LAYER).await()
        val original = source.create(database, listOf("p", "reports")).await()
        database.run { transaction -> repeat(7) { transaction.set(original.pack(it), byteArrayOf(it.toByte())) } }
        fun migration() = DirectoryTreeMigration(
            DirectoryTreeMigration.Configuration(sourceNodes, sourceData),
            DirectoryTreeMigration.Configuration(targetNodes, targetData),
        )
        suspend fun inventory(migration: DirectoryTreeMigration) = listOf(
            database.readSuspend { migration.inspect(it, listOf("p", "reports")) },
            database.readSuspend { migration.inspect(it, listOf("p")) },
        )
        val migration = migration()
        val reviewed = inventory(migration)
        database.runSuspend { migration.prepare(it, reviewed) }
        database.runSuspend { migration.copyBatch(it, reviewed.last()) }
        database.runSuspend { migration.copyBatch(it, reviewed.first(), keyLimit = 2) }
        val abandoned = database.createTransaction()
        try { migration.copyBatch(abandoned, reviewed.first(), keyLimit = 3) }
        finally { abandoned.close() }
        // A new runner knows neither whether the previous attempt completed nor its cursor.
        val restarted = migration()
        restarted.copyAndVerify(database, inventory(restarted), keyLimit = 2)
        val copied = target.open(database, listOf("p", "reports")).await()
        repeat(7) { index ->
            assertContentEquals(byteArrayOf(index.toByte()), database.readSuspend { it.get(copied.pack(index)).await() })
            assertContentEquals(byteArrayOf(index.toByte()), database.readSuspend { it.get(original.pack(index)).await() })
        }
        restarted.copyAndVerify(database, inventory(restarted), keyLimit = 2)
        // A collision is an error, not an instruction to overwrite destination data.
        database.run { it.set(copied.pack(3), byteArrayOf(99)) }
        assertFailsWith<IllegalStateException> { restarted.copyAndVerify(database, inventory(restarted), keyLimit = 2) }
        assertContentEquals(byteArrayOf(99), database.readSuspend { it.get(copied.pack(3)).await() })
        assertContentEquals(byteArrayOf(3), database.readSuspend { it.get(original.pack(3)).await() })
    }

    @Test
    fun runnerRejectsIncompleteInventoryAndInvalidLimitsBeforeCopying() = FoundationDbTestHarness().runAndReset {
        val sourceNodes = Subspace(prefixBytes("invalid-source-nodes"))
        val sourceData = Subspace(prefixBytes("invalid-source-data"))
        val targetNodes = Subspace(prefixBytes("invalid-target-nodes"))
        val targetData = Subspace(prefixBytes("invalid-target-data"))
        val source = DirectoryLayer(sourceNodes, sourceData)
        val target = DirectoryLayer(targetNodes, targetData)
        source.create(database, listOf("records")).await()
        val migration = DirectoryTreeMigration(
            DirectoryTreeMigration.Configuration(sourceNodes, sourceData),
            DirectoryTreeMigration.Configuration(targetNodes, targetData),
        )
        val entry = database.readSuspend { migration.inspect(it, listOf("records")) }
        assertFailsWith<IllegalArgumentException> { migration.copyAndVerify(database, listOf(entry), keyLimit = 0) }
        assertFailsWith<IllegalStateException> { migration.copyAndVerify(database, emptyList()) }
        assertFalse(target.exists(database, listOf("records")).await())
        assertEquals(0, database.readSuspend { it.getRange(Range.startsWith(targetNodes.getKey())).asList().await().size })
    }
}
