package maryk.foundationdb

import com.apple.foundationdb.ReadTransaction as JavaReadTransaction
import java.util.concurrent.CompletableFuture
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import maryk.foundationdb.directory.DirectoryLayer
import maryk.foundationdb.directory.DirectoryTreeMigration
import maryk.foundationdb.subspace.Subspace
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class DirectoryMigrationCursorTest {
    @Test
    fun verificationUsesTheCursorFromBeforeTheFirstReadSuspends() = FoundationDbTestHarness().runAndReset {
        val sourceNodes = Subspace(prefixBytes("source-nodes"))
        val sourceData = Subspace(prefixBytes("source-data"))
        val targetNodes = Subspace(prefixBytes("target-nodes"))
        val targetData = Subspace(prefixBytes("target-data"))
        val path = listOf("records")
        val records = DirectoryLayer(sourceNodes, sourceData).create(database, path).await()
        val first = byteArrayOf(1)
        val second = byteArrayOf(2)
        database.run { transaction ->
            transaction.set(records.getKey() + first, byteArrayOf(3))
            transaction.set(records.getKey() + second, byteArrayOf(4))
        }
        val migration = DirectoryTreeMigration(
            DirectoryTreeMigration.Configuration(sourceNodes, sourceData),
            DirectoryTreeMigration.Configuration(targetNodes, targetData),
        )
        val entry = database.readSuspend { migration.inspect(it, path) }
        migration.copyAndVerify(database, listOf(entry))

        database.readSuspend { transaction ->
            val release = CompletableFuture<Unit>()
            val delayedReads = object : JavaReadTransaction by transaction.delegate {
                override fun get(key: ByteArray) = release.thenCompose { transaction.delegate.get(key) }
            }
            coroutineScope {
                val progress = async(start = CoroutineStart.UNDISPATCHED) {
                    migration.verifyBatch(ReadTransaction(delayedReads), entry, first)
                }
                assertFalse(progress.isCompleted)
                first[0] = second[0]
                release.complete(Unit)

                val verified = progress.await()
                assertEquals(1, verified.copiedKeys)
                assertContentEquals(second, verified.nextSuffix)
            }
        }
    }
}
