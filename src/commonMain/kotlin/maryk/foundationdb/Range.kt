package maryk.foundationdb

/**
 * Inclusive/exclusive key range descriptor.
 */
expect class Range(begin: ByteArray, end: ByteArray) {
    val begin: ByteArray
    val end: ByteArray

    override fun equals(other: Any?): Boolean
    override fun hashCode(): Int

    companion object {
        /** Takes a snapshot of [prefix] and constructs the bounds covering its keys. */
        fun startsWith(prefix: ByteArray): Range
    }
}
