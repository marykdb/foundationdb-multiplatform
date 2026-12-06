@file:OptIn(ExperimentalAtomicApi::class, ExperimentalNativeApi::class, NativeRuntimeApi::class)

package maryk.foundationdb

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.experimental.ExperimentalNativeApi
import kotlin.native.runtime.GC
import kotlin.native.runtime.NativeRuntimeApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class NativeUnclosedWarningsTest {
    @Test
    fun reportsUnclosedResourcesWhenEnabled(): Unit = runBlocking {
        val fdb = FDB.selectAPIVersion(ApiVersion.LATEST)
        val warnings = Channel<String>(Channel.UNLIMITED)
        try {
            fdb.setUnclosedWarning(false)
            assertNull(NativeUnclosedWarnings.watch("disabled", AtomicInt(0)) { warnings.trySend(it) })
            fdb.setUnclosedWarning(true)
            discardWatch("closed", AtomicInt(1), warnings)
            discardWatch("test transaction", AtomicInt(0), warnings)
            withTimeout(10_000) {
                while (true) {
                    GC.collect()
                    val warning = warnings.tryReceive().getOrNull()
                    if (warning != null) {
                        assertEquals("FoundationDB test transaction became unreachable without being closed.", warning)
                        break
                    }
                    delay(20)
                }
            }
            assertTrue(warnings.tryReceive().isFailure)
        } finally {
            fdb.setUnclosedWarning(false)
            warnings.close()
        }
    }

    private fun discardWatch(kind: String, closed: AtomicInt, warnings: Channel<String>) {
        assertNotNull(NativeUnclosedWarnings.watch(kind, closed) { warnings.trySend(it) })
    }
}
