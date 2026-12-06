# Portable API guide

The common API exposes FoundationDB client capabilities with Kotlin types. It follows
supported Java client behavior while providing coroutine-friendly futures and iteration.
JVM-specific integration is available through `maryk.foundationdb.jvm`.

## Client lifecycle

FoundationDB's network is process-wide. Close iterators, transactions and databases
when their work is complete. The database, transaction, tenant and closeable iterator
types implement Kotlin's `AutoCloseable` for scoped `use { … }` blocks.
Before a Native process exits, its host application must
call `FDB.instance().shutdown()` after its final FoundationDB operation. Native shutdown
stops the network and joins its worker before returning. Shutdown is terminal: the
network cannot be restarted in the same process. Libraries sharing a client should
leave final shutdown to the host rather than stopping it when one database closes.

## Transactions and cancellation

Use `runSuspend` and `readSuspend` for suspending transaction blocks. Each retry attempt
runs as a supervised child of the caller. Context overloads can override dispatcher,
name and other context elements; Job overrides are rejected to preserve cancellation
ownership. Retry blocks must be safe to execute more than once. These overloads control
the user block, not FoundationDB's network thread or every Java callback.

`FdbFuture.await()` owns cancellation: cancelling the waiting coroutine requests
cancellation of the source operation. `awaitObserved()` cancels only the wait.
`FdbFuture.asDeferred(scope)` and `Deferred.asFdbFuture()` default to
`FutureCancellation.OBSERVE`. Choose `PROPAGATE` when the adapter owns its source.
Adapting a lazy Deferred starts it. Ordinary exceptional completion is distinct from
future cancellation. Custom FdbFuture implementations must implement `awaitObserved`.

`AsyncUtil.getAll` and `whenAll` wait for all inputs, including exceptional completions.
`whenAny` waits for one; an empty collection remains pending until cancelled. Completion
and handler helpers observe their input and handler-returned futures without cancelling
them when their result is cancelled. Cancel input operations explicitly when you own
them. `whileTrue` owns the operation produced by each invocation of its body.

Database and tenant retry operations own their transaction. Cancelling their future
cancels the active body or commit and closes the transaction; a replacement delivered
by an in-flight retry is closed when it arrives. An observed wait leaves this ownership
with the operation. Explicit transaction contexts retain caller close ownership.

Cancellation is best effort. In particular, cancellation of an administration operation
does not guarantee that its transaction did not commit.

## Streaming and collection

`AsyncIterable.asFlow()` is cold and backpressured: each collector obtains a fresh
iterator. Completion, failure and cancellation release it. Collect within the originating
transaction's lifetime; a Flow does not extend that lifetime or retry partially emitted
results. Collection helpers acquire their iterator eagerly and own its cleanup.
If cleanup also fails, an existing read, consumer or cancellation failure remains primary.
Only one consumer should advance a cursor.

List-backed `closeableAsyncIterator` factories close exactly once when exhaustion is
observed through `hasNext` or `onHasNext`, or when explicitly closed/cancelled. Closed
list cursors report no remaining rows and `next` throws. Close after early termination.

`TenantManagement.openTenantsIterator` owns a transaction and closes it on exhaustion
or read failure. Close or cancel it after early termination. `listTenantsFlow` creates a
fresh iterator and transaction per collector. Materialized `listTenants` can retry its
whole read; a partially emitted tenant stream does not retry automatically. Resume a
stream from application-owned progress after explicitly reopening it.

Plain, mapped and tenant range limits must be nonnegative. Zero means unlimited.
Finite range summaries distinguish exhaustion from additional available rows and retain
the last returned key, including when the terminal page is empty.

Locality boundary iterators own a separate transaction, including when created from a
caller transaction. The iterator closes its transaction on exhaustion or a read failure.
It leaves the caller's options alone and can finish after the caller closes its transaction.
An already available successful read version is copied. Native boundary reads retry
retryable errors and resume after the last emitted boundary. Close the iterator after
early termination; materialized boundary reads manage cleanup automatically.

## Values and key utilities

`TupleInteger` is an immutable exact integer representation with comparison, decimal
parsing, magnitude bytes and numeric conversions. Arithmetic is excluded. Tuple encoding
supports magnitudes up to 255 bytes. `toLongExact` rejects overflow; Number conversions
retain Java truncation semantics. JVM extensions convert to and from `java.math.BigInteger`.
No third-party arithmetic dependency is required. Versionstamp offsets use two bytes
before API 520 and four bytes otherwise.

`IterableComparator` follows FoundationDB tuple ordering for supported values, including
UTF-8 strings, bytes, nulls, numeric values and nested tuples. It stops at the first
difference. Arbitrary application-specific Comparable objects are outside the tuple domain.

`MappedKeyValue` extends `KeyValue` and retains its data-class constructor, copy and
component methods. Equality compares byte arrays by content and includes secondary range
results. Plain and mapped rows are unequal in both directions. Public Native KeyValue
construction copies its inputs; hash values are not a persisted storage format.

Byte-array replacement matches only within the selected source slice, uses non-overlapping
matches and does not mutate inputs. Invalid slices and oversized results are rejected.
Null sources return null; null replacements delete matching bytes; null or empty patterns
return a copy of the selected slice.

Single-key conflict methods cover only the exact key, including an empty user key.
To fence an entire namespace, explicitly add a conflict range using
`Range.startsWith(prefix)`. Snapshot conditional read-conflict methods are no-ops.

## Events and JVM integration

Pass an `EventKeeper` to `FDB.open(events = keeper)` to collect events from the
database's transactions. Pass a different keeper to `database.createTransaction(keeper)`
to collect one transaction's events separately. Callbacks can arrive concurrently.
Both backends report range fetches and returned rows. Native also records the decoded
key and value bytes, fetch duration and failed pages. JNI and Java direct-buffer
counters apply to JVM operations.

On Native, `FDB.setUnclosedWarning(true)` enables diagnostics for subsequently
opened databases, tenants and transactions. A warning can be emitted when the
resource becomes unreachable. Explicit `close()` or `use { … }` controls its lifetime.

`maryk.foundationdb.jvm` provides executor overloads, runtime controls,
ByteBuffer/Stream helpers, CompletableFuture bridges and access to live official Java
objects. Wrappers and Java objects share close ownership. Use the common retry API:
calling Java `onError` directly transfers ownership outside the wrapper and invalidates
its Java transaction view. Future bridges forward explicit cancellation.
Deprecated Cluster APIs and server workload/testing internals are outside the common API.

`Event` supports custom events. `FdbEvent` supplies predefined events, and
`MapEventKeeper` is thread-safe.

## Upgrade compatibility

Directory and asynchronous iteration contracts are implementable interfaces.
`DirectorySubspace` is both a `Subspace` and a `Directory`; partition roots reject
namespace operations. Existing consumers need recompilation for these hierarchy changes.

Native mixed-prefix subspaces and old directory partitions require explicit upgrade
handling. Canonical Native access to recognizable old partition metadata throws
`DirectoryMigrationRequiredException`, a `DirectoryVersionException` subtype. There is
no equivalent JVM detector or reliable inference for arbitrary raw keys. Read the
[short Native upgrade guide](native-layout-upgrade.md) and
[migration details](migrations.md) before opening affected data. The offline migration
runner verifies copied data, retains the source and leaves application cutover explicit.

On Native, `open` and `exists` can read a directory layer with a newer minor metadata
version. `createOrOpen` requires write compatibility even for an existing directory.

## Development checks

Native test binaries wrap Kotlin's generated test launcher and shut down FoundationDB
after the selected tests finish, including failed runs. This leaves filters, reporting
and failure exit codes with Kotlin's runner while stopping the network before process
teardown. Legacy API tests still run in separate processes because API selection and
network shutdown apply to the whole process.

`checkKotlinAbi` checks JVM and Native API baselines in `api/`. Use `updateKotlinAbi`
only for reviewed API changes. These baselines do not make earlier breaking changes
binary compatible.

`./gradlew checkExternalConsumer` uses `verification/check-external-consumer.gradle.kts`
to compile independent Gradle consumers against generated artifacts in an isolated filesystem
Maven repository under `build/`. It checks the
root and JVM coordinates, plus JVM POM-only resolution, without project substitution
or explicitly adding the exposed coroutine/Java dependencies. It publishes nothing remotely.

Linux ARM64 is a target, not a Kotlin/Native compiler host. CI cross-links tests on
Linux x64 against a verified ARM64 C client and executes them on an ARM64 runner.
See [Kotlin/Native target support](https://kotlinlang.org/docs/native-target-support.html).

The optional Native counter benchmark runs with
`-PfoundationDbNativeTestFilter=maryk.foundationdb.MetricsBenchmarkNativeTest.*`.
Timing results are diagnostic rather than performance assertions.
