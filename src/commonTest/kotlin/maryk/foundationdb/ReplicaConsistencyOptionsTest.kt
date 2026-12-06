package maryk.foundationdb

import maryk.foundationdb.options.apply
import maryk.foundationdb.options.transactionOptions
import kotlin.test.Test
import kotlin.test.assertContentEquals

class ReplicaConsistencyOptionsTest {
    private val harness = FoundationDbTestHarness()

    @Test
    fun acceptsTheNewReplicaOptionsOnARealRead() = harness.runAndReset {
        val key = key("txn", "options", "7.4-replica-check")
        val value = byteArrayOf(42)
        database.runSuspend { it.set(key, value) }

        val options = transactionOptions {
            timeout(5_000)
            consistencyCheckRequiredReplicas(1)
            enableReplicaConsistencyCheck()
        }
        database.createTransaction().use { transaction ->
            transaction.options().apply(options)
            assertContentEquals(value, transaction.get(key).await())
        }
    }
}
