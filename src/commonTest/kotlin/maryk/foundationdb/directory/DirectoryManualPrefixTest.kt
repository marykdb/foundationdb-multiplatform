package maryk.foundationdb.directory

import kotlinx.coroutines.CompletableDeferred
import maryk.foundationdb.FdbFuture
import maryk.foundationdb.ReadTransaction
import maryk.foundationdb.Transaction
import maryk.foundationdb.TransactionContext
import maryk.foundationdb.fdbFuture
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import maryk.foundationdb.FoundationDbTestHarness
import maryk.foundationdb.runSuspend
import maryk.foundationdb.subspace.Subspace

class DirectoryManualPrefixTest {
    private val harness = FoundationDbTestHarness()

    @Test
    fun manualPrefixDisallowedByDefault() = harness.runAndReset {
        val layer = DirectoryLayer.getDefault()
        val customPrefix = byteArrayOf(0x19, 0x01)
        assertFailsWith<Throwable> {
            database.runSuspend { txn ->
                layer.create(txn, listOf(namespace, "manual", "nope"), prefix = customPrefix).await()
            }
        }
    }

    @Test
    fun manualPrefixAllowedWhenEnabled() = harness.runAndReset {
        // Use a namespaced directory layer so manual prefixes don't leak into the shared default layer
        val nodeSubspace = Subspace(harness.prefixBytes("directory", "manual", "nodes"))
        val contentSubspace = Subspace(harness.prefixBytes("directory", "manual", "content"))
        val layer = DirectoryLayer.from(nodeSubspace, contentSubspace, allowManualPrefixes = true)
        val path = listOf(namespace, "manual", "ok")
        val customPrefix = byteArrayOf(0x19, 0x02)

        val dir = database.runSuspend { txn -> layer.create(txn, path, prefix = customPrefix).await() }
        assertContentEquals(customPrefix, dir.pack())

        // reopen and ensure prefix is reused
        val reopened = database.runSuspend { txn -> layer.open(txn, path).await() }
        assertContentEquals(customPrefix, reopened.pack())
    }

    @Test
    fun registeringExistingDataAtAManualPrefixPreservesTheBytes() = harness.runAndReset {
        val layer = DirectoryLayer.from(Subspace(prefixBytes("nodes")), Subspace(prefixBytes("content")), true)
        val prefix = prefixBytes("existing-data")
        val key = prefix + byteArrayOf(0)
        database.run { it.set(key, byteArrayOf(1)) }

        val directory = layer.create(database, listOf("adopted"), prefix = prefix).await()
        assertContentEquals(prefix, directory.getKey())
        assertContentEquals(byteArrayOf(1), database.runSuspend { it.get(key).await() })
    }

    @Test
    fun rejectedManualPrefixDoesNotCreateParentDirectories() = harness.runAndReset {
        val layer = DirectoryLayer.from(Subspace(prefixBytes("nodes")), Subspace(prefixBytes("content")), true)
        val claimed = prefixBytes("claimed")
        layer.create(database, listOf("existing"), prefix = claimed).await()

        database.runSuspend { transaction ->
            assertFailsWith<RuntimeException> {
                layer.create(transaction, listOf("new-parent", "rejected"), prefix = claimed).await()
            }
        }
        assertFalse(layer.exists(database, listOf("new-parent")).await())
    }

    @Test
    fun queuedCreationUsesTheOriginalPathLayerAndPrefix() = harness.runAndReset {
        val directory = DirectoryLayer.from(Subspace(prefixBytes("nodes")), Subspace(prefixBytes("content")), true).asDirectory()
        val release = CompletableDeferred<Unit>()
        val delayed = object : TransactionContext {
            override fun <T> run(block: (Transaction) -> T): T = database.run(block)
            override fun <T> read(block: (ReadTransaction) -> T): T = database.read(block)
            override fun <T> readAsync(block: (ReadTransaction) -> FdbFuture<T>): FdbFuture<T> = database.readAsync(block)
            override fun <T> runAsync(block: (Transaction) -> FdbFuture<T>): FdbFuture<T> = fdbFuture {
                release.await()
                database.runAsync(block).await()
            }
        }
        val path = mutableListOf("original")
        val layer = byteArrayOf(1)
        val prefix = prefixBytes("original-prefix")
        val expected = prefix.copyOf()
        val request = directory.create(delayed, path, layer, prefix)
        path[0] = "changed"
        layer.fill(2)
        prefix[prefix.lastIndex] = 0
        release.complete(Unit)

        val created = request.await()
        assertEquals(listOf("original"), created.path)
        assertContentEquals(expected, created.getKey())
        assertContentEquals(byteArrayOf(1), created.layer)
        created.layer.fill(3)
        assertContentEquals(byteArrayOf(1), created.layer)
    }
}
