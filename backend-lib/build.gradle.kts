import com.android.build.api.artifact.SingleArtifact
import com.google.protobuf.gradle.id
import com.google.protobuf.gradle.proto
import org.gradle.api.GradleException
import java.io.File

plugins {
    id("org.mozilla.rust-android-gradle.rust-android")
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
    id("zcash-sdk.android-conventions")
    id("org.jetbrains.dokka")
    id("com.google.protobuf")
    id("wtf.emulator.gradle")
    id("zcash-sdk.emulator-wtf-conventions")
    id("maven-publish")
    id("signing")
    id("zcash-sdk.publishing-conventions")
}

val requestedTaskNames = gradle.startParameter.taskNames

fun String.requestsAndroidTestNativeFixtures() =
    contains("AndroidTest", ignoreCase = true) ||
        contains("EmulatorWtf", ignoreCase = true) ||
        contains("connected", ignoreCase = true)

fun String.requestsProductionNativeArtifact(): Boolean {
    val taskName = substringAfterLast(":")
    val isAssembleTask = taskName.startsWith("assemble", ignoreCase = true)
    val isBundleTask = taskName.startsWith("bundle", ignoreCase = true)
    val isReleaseTask = taskName.contains("Release", ignoreCase = true)
    val isBenchmarkTask = taskName.contains("Benchmark", ignoreCase = true)

    return taskName.equals("assemble", ignoreCase = true) ||
        taskName.equals("build", ignoreCase = true) ||
        taskName.startsWith("publish", ignoreCase = true) ||
        isAssembleTask && (isReleaseTask || isBenchmarkTask) ||
        isBundleTask && (isReleaseTask || isBenchmarkTask)
}

val enableAndroidTestNativeFixtures =
    requestedTaskNames.any { taskName ->
        taskName.requestsAndroidTestNativeFixtures()
    }

val isSlipstreamEnabled = project.property("IS_SLIPSTREAM_ENABLED").toString().toBoolean()

val isOhttpTraceEnabled =
    findProperty("ZODL_OHTTP_TRACE")?.toString().toBoolean() ||
        !findProperty("ZCASH_OHTTP_TRACE_PREFIX")?.toString().isNullOrBlank()

val productionNativeArtifactTasksWithOhttpTrace =
    if (isOhttpTraceEnabled) {
        requestedTaskNames.filter { taskName -> taskName.requestsProductionNativeArtifact() }
    } else {
        emptyList()
    }

fun failOhttpTraceInRelease(tasks: List<String>): Nothing =
    throw GradleException(
        "The ohttp-trace Cargo feature (ZODL_OHTTP_TRACE / ZCASH_OHTTP_TRACE_PREFIX) is for QA and " +
            "E2E builds only and must not reach a release native library. Conflicting task(s): " +
            tasks.joinToString()
    )

if (productionNativeArtifactTasksWithOhttpTrace.isNotEmpty()) {
    failOhttpTraceInRelease(productionNativeArtifactTasksWithOhttpTrace)
}

// Also on the resolved task graph, so a release, benchmark or publish task reached through any other
// entry point (an aggregate or custom task) cannot package a trace-enabled library either.
if (isOhttpTraceEnabled) {
    gradle.taskGraph.whenReady {
        val releaseTasks =
            allTasks
                .map { it.path }
                .filter { path ->
                    val name = path.substringAfterLast(":")
                    name.contains("Release", ignoreCase = true) ||
                        name.contains("Benchmark", ignoreCase = true) ||
                        name.startsWith("publish", ignoreCase = true)
                }
        if (releaseTasks.isNotEmpty()) failOhttpTraceInRelease(releaseTasks)
    }
}

val productionNativeArtifactTasksWithAndroidFixtures =
    if (enableAndroidTestNativeFixtures) {
        requestedTaskNames.filter { taskName ->
            taskName.requestsProductionNativeArtifact()
        }
    } else {
        emptyList()
    }

if (productionNativeArtifactTasksWithAndroidFixtures.isNotEmpty()) {
    throw GradleException(
        "Do not run Android test tasks and production native artifact tasks in the same " +
            "Gradle invocation. Android test tasks enable the android-test-fixtures Cargo " +
            "feature globally for backend-lib native builds. Split these into separate " +
            "commands. Conflicting production task(s): " +
            productionNativeArtifactTasksWithAndroidFixtures.joinToString()
    )
}

// Publishing information

mavenPublishing {
    coordinates(
        artifactId = "zcash-android-backend"
    )
}

android {
    namespace = "cash.z.ecc.android.backend"

    buildFeatures {
        buildConfig = true
    }

    useLibrary("android.test.runner")

    defaultConfig {
        consumerProguardFiles("proguard-consumer.txt")
    }

    buildTypes {
        getByName("debug").apply {
            // test builds exceed the dex limit because they pull in large test libraries
            isMinifyEnabled = false
        }
        getByName("release").apply {
            isMinifyEnabled = project.property("IS_MINIFY_SDK_ENABLED").toString().toBoolean()
            proguardFiles.addAll(
                listOf(
                    getDefaultProguardFile("proguard-android-optimize.txt"),
                    File("proguard-project.txt")
                )
            )
        }
        create("benchmark") {
            // We provide the extra benchmark build type just for benchmarking purposes
            initWith(buildTypes.getByName("release"))
            matchingFallbacks += listOf("release")
        }
    }

    sourceSets.getByName("main") {
        proto { srcDir("src/main/proto") }
    }

    lint {
        baseline = File("lint-baseline.xml")
    }
}

cargo {
    module = "."
    libname = "zcashwalletsdk"

    // Read RUST_ANDROID_ABIS from environment first, then Gradle property, or default to all ABIs.
    // This allows CI to build a subset of ABIs (e.g., x86_64 only for emulator tests) to save disk space.
    val rustAbisInput = System.getenv("RUST_ANDROID_ABIS")
        ?: findProperty("RUST_ANDROID_ABIS")?.toString()
        ?: "arm,arm64,x86,x86_64"

    val validAbis = setOf("arm", "arm64", "x86", "x86_64")
    val requestedAbis = rustAbisInput.split(",").map { it.trim() }

    requestedAbis.forEach { abi ->
        if (abi !in validAbis) {
            throw GradleException(
                "Invalid ABI '$abi' in RUST_ANDROID_ABIS. Valid values: ${validAbis.joinToString(", ")}"
            )
        }
    }

    targets = requestedAbis
    val minSdkVersion = project.property("ANDROID_MIN_SDK_VERSION").toString().toInt()
    apiLevels = requestedAbis.associateWith { minSdkVersion }
    profile = "release"
    extraCargoBuildArguments = run {
        val features = mutableListOf<String>()
        if (isSlipstreamEnabled) {
            // The Slipstream sync-engine JNI surface is a Cargo feature (previously it was an
            // always-linked path dependency); enabling it keeps the `Java_com_zodl_slipstream_*`
            // exports in libzcashwalletsdk.so for builds that ship :slipstream-lib.
            features.add("slipstream")
        }
        if (enableAndroidTestNativeFixtures) {
            // Test-only fixture exports.
            features.add("android-test-fixtures")
        }
        if (isOhttpTraceEnabled) {
            features.add("ohttp-trace")
        }
        if (features.isEmpty()) emptyList() else listOf("--features", features.joinToString(","))
    }
    prebuiltToolchains = true
    // To force the compiler to use the given page size
    // See the new Android 16 KB page size requirement for more details:
    // https://developer.android.com/about/versions/15/behavior-changes-all#16-kb
    exec = { spec, _ ->
        spec.environment["RUST_ANDROID_GRADLE_CC_LINK_ARG"] = "-Wl,-z,max-page-size=16384"
        // `--cfg zcash_voting` is currently a no-op: `mod voting;` in lib.rs is an unconditional
        // module declaration (not `#[cfg(zcash_voting)]`-gated), and nothing else in this crate
        // reads this cfg either (see backend-lib/Cargo.toml's `zcash_voting` dependency comment
        // for the historical "how to re-enable" note this flag was originally written for, back
        // when voting was toggled by commenting out its Cargo.toml dependency block instead).
        // Kept as a cheap, harmless forward-compatible hook in case gating returns; not required
        // for today's build. Appended (not assigned) so CI/dev-set ambient RUSTFLAGS survive.
        val existingRustflags = spec.environment["RUSTFLAGS"]?.toString()
        spec.environment["RUSTFLAGS"] =
            listOfNotNull(existingRustflags?.takeIf { it.isNotBlank() }, "--cfg zcash_voting")
                .joinToString(" ")
    }
    // GUI-launched IDEs (Android Studio from Finder/Dock) inherit a minimal PATH that omits
    // ~/.cargo/bin, so the rustup `cargo`/`rustc` shims are not found and cargoBuild fails with
    // "Cannot run program 'rustc'". When rustup is installed in its default location, point the
    // plugin at the absolute shim paths so the native build no longer depends on the daemon's PATH.
    File(System.getProperty("user.home"), ".cargo/bin").let { cargoBin ->
        val rustc = File(cargoBin, "rustc")
        val cargo = File(cargoBin, "cargo")
        if (rustc.exists() && cargo.exists()) {
            rustcCommand = rustc.absolutePath
            cargoCommand = cargo.absolutePath
        }
    }
}

// As a workaround to the Gradle (starting from v7.4.1) and Rust Android Gradle plugin (starting from v0.9.3)
// incompatibility issue we need to add rust jni directory manually. See
// https://github.com/mozilla/rust-android-gradle/issues/118
// Note: inside `matching`, a plain `name` resolves to the project name, so always use `it.name`.
project.afterEvaluate {
    // The Rust Android plugin only copies the ABIs requested by the current invocation, so remove
    // earlier outputs (e.g. test fixture builds of other ABIs) to keep them out of the package.
    val cleanRustJniLibs =
        tasks.register<Delete>("cleanRustJniLibs") {
            delete(layout.buildDirectory.dir("rustJniLibs/android"))
        }
    tasks
        .matching {
            it.name.matches("^merge.+JniLibFolders$".toRegex())
        }
        .configureEach {
            // Only the aggregate task: the per-ABI tasks depend on the requested ABIs.
            dependsOn("cargoBuild")
            // Fix for mergeDebugJniLibFolders UP-TO-DATE. Unlike `inputs.dir`, `inputs.files`
            // accepts a directory that does not exist, e.g. with `-x cargoBuild`.
            inputs
                .files(layout.buildDirectory.dir("rustJniLibs/android"))
                .withPropertyName("rustJniLibs")
                .withPathSensitivity(PathSensitivity.RELATIVE)
        }
    tasks
        .matching {
            it.name.matches("^cargoBuild.+".toRegex())
        }
        .configureEach {
            dependsOn(cleanRustJniLibs)
        }
    tasks
        .matching {
            it.name.startsWith("cargoBuild")
        }
        .configureEach {
            inputs.property("androidTestNativeFixtures", enableAndroidTestNativeFixtures)
            inputs.property("slipstreamEnabled", isSlipstreamEnabled)
            inputs.property("ohttpTraceEnabled", isOhttpTraceEnabled)
        }
}

// Every remote publish task depends on this, see zcash-sdk.publishing-conventions.
androidComponents {
    onVariants(selector().withName("release")) { variant ->
        val releaseAar = variant.artifacts.get(SingleArtifact.AAR)
        val ndkDirectory = sdkComponents.ndkDirectory
        val verifier = rootProject.file("scripts/verify-release-aar.py")

        tasks.register<Exec>("verifyReleaseAar") {
            inputs.file(releaseAar)
            // Resolved on execution, so that no other task requires the NDK to be installed.
            doFirst {
                val prebuilt = ndkDirectory.get().asFile.resolve("toolchains/llvm/prebuilt")
                val readelf =
                    prebuilt
                        .listFiles()
                        .orEmpty()
                        .map { it.resolve("bin/llvm-readelf") }
                        .singleOrNull { it.isFile }
                        ?: throw GradleException("Expected one llvm-readelf under $prebuilt")
                commandLine("python3", "-I", "-B", verifier, "--readelf", readelf, releaseAar.get().asFile)
            }
        }
    }
}

protobuf {
    protoc {
        artifact = libs.protoc.compiler.get().asCoordinateString()
    }
    plugins {
        id("java") {
            artifact = libs.protoc.gen.java.get().asCoordinateString()
        }
    }
    generateProtoTasks {
        all().forEach {
            it.plugins {
                id("java") {
                    option("lite")
                }
            }
            it.builtins {
                id("kotlin") {
                    option("lite")
                }
            }
        }
    }
}

dependencies {
    api(projects.lightwalletClientLib)
    api(libs.ktor.core)

    implementation(libs.androidx.annotation)
    implementation(libs.bundles.protobuf)

    // Kotlin
    implementation(libs.kotlin.stdlib)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.coroutines.android)

    // Tests
    testImplementation(libs.kotlin.test)
    testImplementation(libs.kotlinx.coroutines.test)

    androidTestImplementation(libs.androidx.multidex)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.junit)
    androidTestImplementation(libs.androidx.test.core)
    androidTestImplementation(libs.kotlin.test)
    androidTestImplementation(libs.kotlinx.coroutines.test)

    androidTestImplementation(libs.zcashwalletplgn)
    androidTestImplementation(libs.bip39)
}

tasks {
    getByName("preBuild").dependsOn(register("bugfixTask") {
        doFirst {
            mkdir("build/extracted-include-protos/main")
        }
    })

    /*
     * The Mozilla Rust Gradle plugin caches the native build data under the "target" directory,
     * which does not normally get deleted during a clean. The following task and dependency solves
     * that.
     */
    getByName<Delete>("clean").dependsOn(register<Delete>("cleanRustBuildOutput") {
        delete("target")
    })
}

project.afterEvaluate {
    val cargoTask = tasks.getByName("cargoBuild")
    tasks.getByName("javaPreCompileDebug").dependsOn(cargoTask)
    tasks.getByName("javaPreCompileRelease").dependsOn(cargoTask)
}

fun MinimalExternalModuleDependency.asCoordinateString() =
    "${module.group}:${module.name}:${versionConstraint.displayName}"
