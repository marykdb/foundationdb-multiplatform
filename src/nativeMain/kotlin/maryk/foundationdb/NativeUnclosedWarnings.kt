@file:OptIn(ExperimentalAtomicApi::class, ExperimentalForeignApi::class, ExperimentalNativeApi::class)

package maryk.foundationdb

import kotlinx.cinterop.ExperimentalForeignApi
import platform.posix.fputs
import platform.posix.stderr
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.experimental.ExperimentalNativeApi
import kotlin.native.ref.Cleaner
import kotlin.native.ref.createCleaner

internal class NativeUnclosedWarning(private val cleaner: Cleaner)

internal object NativeUnclosedWarnings {
    private val enabled = AtomicInt(0)

    fun setEnabled(enabled: Boolean) {
        this.enabled.store(if (enabled) 1 else 0)
    }

    fun watch(kind: String, closed: AtomicInt, report: (String) -> Unit = ::warnOnStderr): NativeUnclosedWarning? {
        if (enabled.load() == 0) return null
        // The cleaner owns a detached flag, never the handle or the C pointer.
        val cleaner = createCleaner(Warning(kind, closed, report)) { warning ->
            if (enabled.load() != 0 && warning.closed.load() == 0) {
                warning.report("FoundationDB ${warning.kind} became unreachable without being closed.")
            }
        }
        return NativeUnclosedWarning(cleaner)
    }

    private data class Warning(val kind: String, val closed: AtomicInt, val report: (String) -> Unit)

    private fun warnOnStderr(message: String) {
        fputs("$message\n", stderr)
    }
}
