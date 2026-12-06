package maryk.foundationdb

import foundationdb.c.FDB_LATEST_BINDINGS_API_VERSION
import kotlinx.cinterop.ExperimentalForeignApi

@OptIn(ExperimentalForeignApi::class)
internal const val DEFAULT_API_VERSION: Int = FDB_LATEST_BINDINGS_API_VERSION
internal const val ERROR_PREDICATE_RETRYABLE = 50000
internal const val ERROR_PREDICATE_MAYBE_COMMITTED = 50001
internal const val ERROR_PREDICATE_RETRYABLE_NOT_COMMITTED = 50002
