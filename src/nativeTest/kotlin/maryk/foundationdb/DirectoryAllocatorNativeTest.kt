package maryk.foundationdb

import maryk.foundationdb.directory.HighContentionAllocator
import maryk.foundationdb.subspace.Subspace
import maryk.foundationdb.tuple.Tuple
import kotlin.test.Test
import kotlin.test.assertTrue

class DirectoryAllocatorNativeTest {
    @Test
    fun allocationStartsAtTheLatestCounterWindow() = FoundationDbTestHarness().runAndReset {
        val state = Subspace(prefixBytes("allocator"))
        val counters = state.get(0)
        database.run { transaction ->
            transaction.set(counters.pack(0L), ByteArrayUtil.encodeInt(1))
            transaction.set(counters.pack(64L), ByteArrayUtil.encodeInt(1))
        }

        val allocated = database.runSuspend { HighContentionAllocator(state).allocate(it) }
        assertTrue(Tuple.fromBytes(allocated).getLong(0) in 64L..127L)
    }
}
