[![Download](https://img.shields.io/maven-central/v/io.maryk.foundationdb/foundationdb-multiplatform)](https://central.sonatype.com/artifact/io.maryk.foundationdb/foundationdb-multiplatform)

# FoundationDB Multiplatform

Kotlin Multiplatform bindings for [FoundationDB](https://apple.github.io/foundationdb/). The project wraps the official
Apple-provided Java and C client libraries so the same typed API surface (transactions, futures, options, tuple utilities,
etc.) can be used from JVM code as well as native Apple/Linux binaries.

The repository tracks FoundationDB **7.4.10** with `ApiVersion.LATEST` set to **740**. It is meant for application developers that want:

- A single, coroutine-friendly API surface shared between JVM and Kotlin/Native targets.
- Typed transaction, option, range, tuple and directory APIs on JVM and Native.

## Supported targets

| Platform | Targets |
| -------- | ------- |
| JVM      | linux, macOS (Intel + Apple Silicon) |
| Native   | `macosArm64`, `linuxX64`, `linuxArm64` |

Native artifacts built from this checkout require Kotlin 2.5.0 or later.

> **Windows**: upstream FoundationDB no longer provides Windows client binaries, so the mingw target and the related
> installers were intentionally not implemented. If Apple or another source resumes publishing Windows builds we can revisit this.

## Getting started

The artifacts are published to Maven Central under `io.maryk.foundationdb:foundationdb-multiplatform`.
The [7.4.10 pre-release](https://github.com/apple/foundationdb/releases/tag/7.4.10)
is used by the `7.4.10-SNAPSHOT` development build. This client update is separate from a server upgrade.
If your cluster uses FoundationDB’s RocksDB storage engine, read the upstream rollback matrix before upgrading
the server: the 7.4.10 RocksDB format cannot be opened by 7.4.9 or 7.4.8. The example below uses the published
7.3 binding release.
Add the dependency to any source set that should talk to FoundationDB:

```kotlin
kotlin {
    sourceSets {
        val commonMain by getting {
            dependencies {
                implementation("io.maryk.foundationdb:foundationdb-multiplatform:7.3.81.1")
                implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
            }
        }
    }
}
```

On the JVM the wrapper delegates straight to the official Java bindings. On native targets the project links against the
C client (`libfdb_c`) that ships with FoundationDB. You must install the FoundationDB client libraries for the host OS
before running your binaries. The scripts under `foundationdb/scripts` install them into `foundationdb/bin`;
the Gradle test tasks prefer this project-local client. When launching a JVM application yourself on macOS, use
the actual JDK's `bin/java` if relying on `DYLD_LIBRARY_PATH` to select a project-local `libfdb_c.dylib`.
The system `/usr/bin/java` launcher can discard that override and load an older system client instead.

### Minimal example

```kotlin
import kotlinx.coroutines.runBlocking
import maryk.foundationdb.ApiVersion
import maryk.foundationdb.FDB
import maryk.foundationdb.readSuspend
import maryk.foundationdb.tuple.Tuple

fun main() = runBlocking {
    val fdb = FDB.selectAPIVersion(ApiVersion.LATEST)
    val database = fdb.open()
    try {
        val key = Tuple.from("hello").pack()
        database.run { it.set(key, "world".encodeToByteArray()) }
        val value = database.readSuspend { it.get(key).await() }
        println(value?.decodeToString())
    } finally {
        try {
            database.close()
        } finally {
            fdb.shutdown()
        }
    }
}
```

See the [portable API guide](documentation/api-design.md) for coroutine adapters, streaming,
JVM integration and compatibility. Before upgrading an existing Native database, read the
[layout migration guide](documentation/migrations.md).

Additional examples live in `src/commonTest/kotlin/maryk/foundationdb` and mirror all major FoundationDB features
(range iterators, tuple decoding helpers, management API, etc.).

## Development workflow

- `./gradlew jvmTest` – installs a local FoundationDB server (macOS/Linux), starts it, and runs the JVM tests.
  The test cluster file is generated at `build/testdatastore/fdb.cluster`.
- `./gradlew macosArm64Test`, `linuxX64Test` – build/link and run tests on the matching supported
  compiler host. These tasks also install FoundationDB locally if needed.
- Linux ARM64 tests are cross-compiled on a supported compiler host and executed directly on ARM64.
  See the [development checks](documentation/api-design.md#development-checks) and CI workflow.
- `foundationdb/scripts/install-foundationdb.sh` – helper that downloads the official Apple release for the current host
  and copies `fdbserver`, `fdbcli`, and `libfdb_c` into `foundationdb/bin` for local development.

> Native builds require the FoundationDB client headers. Gradle downloads them automatically (`fdb-headers-${version}.tar.gz`)
> when building Kotlin/Native targets; the generated headers live under `build/foundationdb/headers`.

## Contributing

Bug reports, feature requests, and pull requests are very welcome. Please open an issue describing the desired change.

## License

Apache License 2.0 – see [LICENSE](LICENSE) for the full text.
