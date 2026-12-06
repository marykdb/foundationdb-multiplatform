package maryk.foundationdb

actual class KeySelector actual constructor(
    key: ByteArray,
    actual val orEqual: Boolean,
    actual val offset: Int
) {
    internal val anchor = key.copyOf()
    actual val key: ByteArray get() = anchor.copyOf()

    actual fun add(offset: Int): KeySelector =
        KeySelector(anchor, orEqual, this.offset + offset)

    actual companion object {
        actual fun lastLessThan(key: ByteArray): KeySelector =
            KeySelector(key, orEqual = false, offset = 0)

        actual fun lastLessOrEqual(key: ByteArray): KeySelector =
            KeySelector(key, orEqual = true, offset = 0)

        /**
         * Must mirror FDB's Java bindings:
         * firstGreaterThan(k)  => (k, orEqual=true,  offset=1)
         * firstGreaterOrEqual(k)=> (k, orEqual=false, offset=1)
         */
        actual fun firstGreaterThan(key: ByteArray): KeySelector =
            KeySelector(key, orEqual = true, offset = 1)

        actual fun firstGreaterOrEqual(key: ByteArray): KeySelector =
            KeySelector(key, orEqual = false, offset = 1)
    }
}
