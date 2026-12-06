package maryk.foundationdb

import kotlinx.coroutines.runBlocking
import maryk.foundationdb.directory.DirectoryLayer
import maryk.foundationdb.tuple.Tuple
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

internal class FoundationDbTestHarness {
    @OptIn(ExperimentalUuidApi::class)
    val namespace: String = "maryk-kmp-${Uuid.random()}"
    private val namespaceBytes = namespace.encodeToByteArray()

    private var activeDatabase: Database? = null
    val database: Database get() = checkNotNull(activeDatabase) { "Use the database inside runAndReset" }

    fun key(vararg segments: String): ByteArray =
        keyString(*segments).encodeToByteArray()

    fun keyTuple(vararg segments: String): Tuple =
        Tuple.from(*arrayOf(namespace) + segments)

    fun prefixBytes(vararg segments: String): ByteArray =
        if (segments.isEmpty()) namespaceBytes else keyBytesForSegments(*segments)

    private suspend fun clearNamespace() {
        database.runSuspend { txn ->
            txn.clear(Range.startsWith(namespaceBytes))
            txn.clear(Range.startsWith(keyTuple().pack()))
            // Also clear any directory layer metadata under the namespace root in the default directory layer
            try {
                DirectoryLayer.getDefault()
                    .testDirectoryOrNull()
                    ?.removeIfExists(txn, listOf(namespace))
                    ?.await()
            } catch (_: Throwable) {
                // Ignore cleanup failures; test harness should keep running
            }
        }
    }

    fun runAndReset(block: suspend FoundationDbTestHarness.() -> Unit) = runBlocking {
        check(activeDatabase == null) { "This test harness is already in use" }
        if (!FDB.isAPIVersionSelected()) {
            FDB.selectAPIVersion(ApiVersion.LATEST)
        }
        val opened = FDB.instance().open()
        activeDatabase = opened
        try {
            block()
        } finally {
            try {
                clearNamespace()
            } finally {
                activeDatabase = null
                opened.close()
            }
        }
    }

    private fun keyString(vararg segments: String): String =
        buildString {
            append(namespace)
            for (segment in segments) {
                append('/')
                append(segment)
            }
        }

    private fun keyBytesForSegments(vararg segments: String): ByteArray =
        keyString(*segments).encodeToByteArray()
}

internal fun ByteArray.decodeToUtf8(): String = decodeToString()
