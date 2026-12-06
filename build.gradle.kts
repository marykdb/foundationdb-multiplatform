
import org.jetbrains.kotlin.gradle.dsl.abi.ExperimentalAbiValidation
import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget
import org.jetbrains.kotlin.gradle.plugin.mpp.TestExecutable
import org.jetbrains.kotlin.gradle.targets.native.tasks.KotlinNativeTest
import org.jetbrains.kotlin.gradle.tasks.KotlinCompilationTask
import org.gradle.process.ExecOperations
import java.net.URI
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.WRITE
import java.security.MessageDigest
import java.util.Properties
import java.util.concurrent.Semaphore
import javax.inject.Inject

plugins {
    kotlin("multiplatform") version "2.4.21"
    id("com.vanniktech.maven.publish") version "0.37.0"
    id("org.jetbrains.kotlinx.kover") version "0.9.11"
}

repositories {
    mavenCentral()
}

abstract class FoundationDbTestLease : BuildService<FoundationDbTestLease.Parameters>, AutoCloseable {
    interface Parameters : BuildServiceParameters {
        val lockFile: RegularFileProperty
        val pidFile: RegularFileProperty
        val stopScript: RegularFileProperty
    }

    @get:Inject
    protected abstract val execOperations: ExecOperations

    private var channel: FileChannel? = null

    @Synchronized
    fun acquire() {
        if (channel != null) return

        processLease.acquire()
        try {
            val lockFile = parameters.lockFile.get().asFile.toPath()
            Files.createDirectories(lockFile.parent)
            val openedChannel = FileChannel.open(lockFile, CREATE, WRITE)
            try {
                openedChannel.lock()
                channel = openedChannel
            } catch (failure: Throwable) {
                openedChannel.close()
                throw failure
            }
        } catch (failure: Throwable) {
            processLease.release()
            throw failure
        }
    }

    fun stopBeforeClean() {
        if (parameters.pidFile.get().asFile.isFile) {
            execOperations.exec { commandLine("bash", parameters.stopScript.get().asFile.absolutePath) }
        }
    }

    @Synchronized
    override fun close() {
        val heldChannel = channel ?: return
        channel = null
        try {
            heldChannel.close()
        } finally {
            processLease.release()
        }
    }

    private companion object {
        val processLease = Semaphore(1)
    }
}

class FoundationDbTestLeaseAction(
    private val lease: Provider<FoundationDbTestLease>,
    private val stopBeforeClean: Boolean = false,
) : Action<Task> {
    override fun execute(task: Task) {
        val serverLease = lease.get()
        serverLease.acquire()
        if (stopBeforeClean) serverLease.stopBeforeClean()
    }
}

val localPropertiesFile = rootProject.file("local.properties")
if (localPropertiesFile.isFile) {
    Properties().apply {
        localPropertiesFile.inputStream().use(::load)
    }.forEach { key, value ->
        val name = key.toString()
        val stringValue = value.toString()
        if (!extensions.extraProperties.has(name)) {
            extensions.extraProperties[name] = stringValue
        }
    }
}

val coroutinesVersion = "1.11.0"
val foundationDbDir = rootProject.projectDir.resolve("foundationdb")
val foundationDbScriptsDir = foundationDbDir.resolve("scripts")
val foundationDbTestDirectory = layout.projectDirectory.dir("build/testdatastore")
val foundationDbTestClusterFile = foundationDbTestDirectory.file("fdb.cluster").asFile.absolutePath
val foundationDbStopScript = foundationDbScriptsDir.resolve("stop-fdb-for-tests.sh")
val foundationDbTestLease = gradle.sharedServices.registerIfAbsent("foundationDbTestLease", FoundationDbTestLease::class) {
    // Keep the lock outside the build directory so clean cannot remove it.
    parameters.lockFile.set(layout.projectDirectory.file(".gradle/foundationdb-test.lock"))
    parameters.pidFile.set(foundationDbTestDirectory.file("fdbserver.pid"))
    parameters.stopScript.set(foundationDbStopScript)
}
val foundationDbVersion = "7.3.81"
val foundationDbJavaVersion = foundationDbVersion
val foundationDbNativeDir = layout.buildDirectory.dir("foundationdb")
val foundationDbApiVersion = 730
val foundationDbReleaseBranch = foundationDbVersion

group = "io.maryk.foundationdb"
version = "7.3.81.1"

extensions.extraProperties["foundationDbVersion"] = foundationDbVersion
extensions.extraProperties["foundationDbNativeDir"] = foundationDbNativeDir
val foundationDbHeadersDir = foundationDbNativeDir.map { it.dir("headers") }
val foundationDbHeadersIncludeDir = foundationDbHeadersDir.map { it.dir("include") }
val downloadFoundationDbHeaders = tasks.register("downloadFoundationDbHeaders") {
    val requestedHeadersUrl =
        "https://github.com/apple/foundationdb/releases/download/$foundationDbVersion/fdb-headers-$foundationDbVersion.tar.gz"
    val headerRoot = foundationDbHeadersDir
    inputs.property("version", foundationDbVersion)
    outputs.dir(headerRoot)
    doLast {
        fun download(url: String, destination: File) {
            val connection = URI(url).toURL().openConnection().apply {
                connectTimeout = 15_000
                readTimeout = 30_000
            }
            connection.getInputStream().use { input ->
                Files.copy(input, destination.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        }

        val archive = temporaryDir.resolve("fdb-headers.tar.gz")
        val checksumFile = temporaryDir.resolve("fdb-headers.tar.gz.sha256")
        download(requestedHeadersUrl, archive)
        download("$requestedHeadersUrl.sha256", checksumFile)
        val expectedChecksum = checksumFile.readText()
            .lineSequence()
            .flatMap { Regex("[A-Fa-f0-9]{64}").findAll(it).map { match -> match.value.lowercase() } }
            .firstOrNull()
            ?: error("Could not read SHA-256 checksum from $requestedHeadersUrl.sha256")
        val actualChecksum = MessageDigest.getInstance("SHA-256")
            .digest(archive.readBytes())
            .joinToString("") { "%02x".format(it) }
        check(actualChecksum == expectedChecksum) {
            "Checksum mismatch for $requestedHeadersUrl: expected $expectedChecksum, got $actualChecksum"
        }

        val staged = temporaryDir.resolve("headers")
        val includeDir = staged.resolve("include")
        staged.deleteRecursively()
        project.copy {
            from(project.tarTree(project.resources.gzip(archive)))
            into(includeDir)
        }
        val typesHeaderUrl = "https://raw.githubusercontent.com/apple/foundationdb/$foundationDbReleaseBranch/bindings/c/foundationdb/fdb_c_types.h"
        download(typesHeaderUrl, includeDir.resolve("fdb_c_types.h"))
        val requiredHeaders = listOf("fdb_c.h", "fdb_c_options.g.h", "fdb_c_apiversion.g.h", "fdb.options", "fdb_c_types.h")
        check(requiredHeaders.all { includeDir.resolve(it).isFile }) { "Incomplete FoundationDB $foundationDbVersion headers" }
        staged.resolve(".version").writeText(foundationDbVersion)
        project.sync {
            from(staged)
            into(headerRoot.get().asFile)
        }
    }
}

kotlin {
    @OptIn(ExperimentalAbiValidation::class)
    abiValidation()

    jvm {
        testRuns["test"].executionTask.configure {
            filter {
                val isolated = providers.gradleProperty("foundationDbJvmTestFilter").orNull
                if (isolated == null) {
                    excludeTestsMatching("maryk.foundationdb.LegacyApiVersionTest")
                    excludeTestsMatching("maryk.foundationdb.LegacyVersionstampApiTest")
                } else includeTestsMatching(isolated)
            }
            val localLib = foundationDbDir.resolve("bin/lib").absolutePath
            val sysLib = "/usr/local/lib"
            val pathSeparator = File.pathSeparator
            jvmArgs(
                "--add-opens", "java.base/java.lang.reflect=ALL-UNNAMED",
                "--add-opens", "java.base/java.lang=ALL-UNNAMED",
                "-Djava.library.path=${localLib}${pathSeparator}${sysLib}"
            )
            environment(
                mapOf(
                    "DYLD_LIBRARY_PATH" to localLib,
                    "LD_LIBRARY_PATH" to localLib,
                    "FDB_CLUSTER_FILE" to foundationDbTestClusterFile,
                )
            )
        }
    }
    jvmToolchain(17)
    val macosArm64Target = macosArm64()
    val macosX64Target = macosX64()
    val linuxX64Target = linuxX64()
    val linuxArm64Target = linuxArm64()

    val nativeTargets = listOf(macosArm64Target, macosX64Target, linuxX64Target, linuxArm64Target)
    val headersIncludeDirProvider = foundationDbHeadersIncludeDir.map { it.asFile }
    val hostLibDir = foundationDbDir.resolve("bin/lib").absolutePath
    val crossArmLibrary = providers.gradleProperty("foundationDbLinuxArm64LibraryDir").orNull

    fun KotlinNativeTarget.configureFoundationDbInterop() {
        val includeDir = headersIncludeDirProvider.get()
        val interop = compilations.getByName("main").cinterops.maybeCreate("foundationdb").apply {
            defFile(project.file("src/nativeInterop/cinterop/foundationdb.def"))
            includeDirs(project.files(includeDir))
            compilerOpts("-I${includeDir.absolutePath}", "-DFDB_API_VERSION=$foundationDbApiVersion")
        }
        project.tasks.named(interop.interopProcessingTaskName).configure {
            dependsOn(downloadFoundationDbHeaders)
        }
    }

    nativeTargets.forEach { target ->
        target.configureFoundationDbInterop()
        target.binaries.all {
            val libraryDir = if (target == linuxArm64Target && crossArmLibrary != null) crossArmLibrary else hostLibDir
            linkerOpts("-L$libraryDir", "-lfdb_c", "-Wl,-rpath,$libraryDir")
            linkTaskProvider.configure {
                if (target == linuxArm64Target && crossArmLibrary != null) {
                    inputs.file(file(crossArmLibrary).resolve("libfdb_c.so"))
                    doFirst { check(file(crossArmLibrary).resolve("libfdb_c.so").isFile) { "Missing cross-link ARM64 client library" } }
                } else {
                    dependsOn(installFoundationDB)
                    usesService(foundationDbTestLease)
                }
            }
        }
    }

    sourceSets {
        commonMain {
            dependencies {
                api("org.jetbrains.kotlinx:kotlinx-coroutines-core:$coroutinesVersion")
            }
        }
        commonTest {
            dependencies {
                implementation(kotlin("test"))
            }
        }
        jvmMain {
            dependencies {
                api("org.foundationdb:fdb-java:$foundationDbJavaVersion")
                implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:$coroutinesVersion")
            }
        }
    }
}

val installFoundationDB = tasks.register<Exec>("installFoundationDB") {
    group = "foundationdb"
    description = "Install FoundationDB binaries into foundationdb/bin"
    mustRunAfter(tasks.named("clean"))
    environment("VERBOSE", "1")
    environment("FDB_VERSION", foundationDbVersion)
    commandLine("bash", foundationDbScriptsDir.resolve("install-foundationdb.sh").absolutePath)
    usesService(foundationDbTestLease)
    doFirst(FoundationDbTestLeaseAction(foundationDbTestLease))
}

val startFoundationDBForTests = tasks.register<Exec>("startFoundationDBForTests") {
    group = "verification"
    description = "Start a local fdbserver for tests"
    dependsOn(installFoundationDB)
    environment("FDB_VERSION", foundationDbVersion)
    commandLine("bash", foundationDbScriptsDir.resolve("run-fdb-for-tests.sh").absolutePath)
    usesService(foundationDbTestLease)
    doFirst(FoundationDbTestLeaseAction(foundationDbTestLease))
}

val stopFoundationDBForTests = tasks.register<Exec>("stopFoundationDBForTests") {
    group = "verification"
    description = "Stop the local fdbserver started for tests"
    mustRunAfter(startFoundationDBForTests)
    commandLine("bash", foundationDbStopScript.absolutePath)
    usesService(foundationDbTestLease)
    doFirst(FoundationDbTestLeaseAction(foundationDbTestLease))
}

tasks.named("clean").configure {
    usesService(foundationDbTestLease)
    doFirst(FoundationDbTestLeaseAction(foundationDbTestLease, stopBeforeClean = true))
}

// NativeBinary compiler arguments realize link tasks, so configure after installFoundationDB.
kotlin.targets.withType<KotlinNativeTarget>().configureEach {
    binaries.withType<TestExecutable>().configureEach {
        freeCompilerArgs += listOf("-entry", "maryk.foundationdb.runNativeTests")
    }
}

tasks.named("jvmTest").configure {
    dependsOn(startFoundationDBForTests)
    finalizedBy(stopFoundationDBForTests)
    usesService(foundationDbTestLease)
}

tasks.withType<KotlinNativeTest>().configureEach {
    dependsOn(startFoundationDBForTests)
    finalizedBy(stopFoundationDBForTests)
    usesService(foundationDbTestLease)
    args = args + "--ktest_logger=SIMPLE"
    // API selection is process-wide: the older-version startup regression runs in isolation.
    val filter = providers.gradleProperty("foundationDbNativeTestFilter").orNull
        ?: "*-maryk.foundationdb.LegacyApiVersionTest.*:maryk.foundationdb.LegacyVersionstampApiTest.*:maryk.foundationdb.MetricsBenchmarkNativeTest.*"
    args = args + "--ktest_filter=$filter"
    environment("FDB_CLUSTER_FILE", foundationDbTestClusterFile)
    environment("DYLD_LIBRARY_PATH", foundationDbDir.resolve("bin/lib").absolutePath)
    environment("LD_LIBRARY_PATH", foundationDbDir.resolve("bin/lib").absolutePath)
    environment("PATH", foundationDbDir.resolve("bin").absolutePath + ":" + System.getenv("PATH"))
}

tasks.withType<KotlinCompilationTask<*>>().configureEach {
    compilerOptions.freeCompilerArgs.add("-Xexpect-actual-classes")
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
}

kover {
    reports {
        total {
            html {
                htmlDir.set(layout.projectDirectory.dir("htmlReport"))
            }
        }
    }
}

mavenPublishing {
    publishToMavenCentral()
    signAllPublications()
}

mavenPublishing {
    coordinates(artifactId = "foundationdb-multiplatform")

    pom {
        name.set("foundationdb-multiplatform")
        description.set("Kotlin Multiplatform FoundationDB interface")
        inceptionYear.set("2025")
        url.set("https://github.com/marykdb/foundationdb-multiplatform")
        licenses {
            license {
                name.set("The Apache License, Version 2.0")
                url.set("https://www.apache.org/licenses/LICENSE-2.0.txt")
                distribution.set("https://www.apache.org/licenses/LICENSE-2.0.txt")
            }
        }

        developers {
            developer {
                id.set("jurmous")
                name.set("Jurriaan Mous")
            }
        }

        scm {
            url.set("https://github.com/marykdb/foundationdb-multiplatform")
            connection.set("scm:git:git://github.com/marykdb/foundationdb-multiplatform.git")
            developerConnection.set("scm:git:ssh://git@github.com:marykdb/foundationdb-multiplatform.git")
        }
    }
}

apply(from = "verification/check-external-consumer.gradle.kts")
