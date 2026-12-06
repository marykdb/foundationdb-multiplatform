package maryk.foundationdb

actual class KeySelector internal constructor(
    internal val delegate: com.apple.foundationdb.KeySelector
) {
    actual constructor(key: ByteArray, orEqual: Boolean, offset: Int) :
        this(com.apple.foundationdb.KeySelector(key.copyOf(), orEqual, offset))

    actual val key: ByteArray
        get() = delegate.key

    actual val orEqual: Boolean
        get() = delegate.orEqual()

    actual val offset: Int
        get() = delegate.offset

    actual fun add(offset: Int): KeySelector =
        KeySelector(delegate.add(offset))

    actual companion object {
        actual fun lastLessThan(key: ByteArray): KeySelector =
            KeySelector(key, orEqual = false, offset = 0)

        actual fun lastLessOrEqual(key: ByteArray): KeySelector =
            KeySelector(key, orEqual = true, offset = 0)

        actual fun firstGreaterThan(key: ByteArray): KeySelector =
            KeySelector(key, orEqual = true, offset = 1)

        actual fun firstGreaterOrEqual(key: ByteArray): KeySelector =
            KeySelector(key, orEqual = false, offset = 1)
    }
}
