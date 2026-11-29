// Gradle wrapper around `daemon-rust/` Cargo crate.
//
// Produces:
//   - openmonitor-daemon             ELF binary, the daemon itself. Shipped
//     inside the APK at jniLibs/<abi>/libopenmonitor-daemon.so so Android's
//     packaging preserves it per-ABI; the app exec's it from
//     `applicationInfo.nativeLibraryDir` at runtime.
//
// Uses manual Cargo tasks instead of rust-android-gradle plugin because the
// plugin (0.9.6) is not compatible with AGP 9.x (BaseExtension removal).
//
// ── Daemon ↔ App handshake key (HMAC-SHA256) ──
//
// The Rust build.rs reads OPENMONITOR_HANDSHAKE_KEY (64-char lowercase hex)
// and embeds it as a compile-time constant. The same key is injected into
// the App via `app/build.gradle.kts` → `BuildConfig.DAEMON_HANDSHAKE_KEY`.
// Both come from `local.properties::daemon.handshake.key` so a single line
// edit (or `./gradlew rotateHandshakeKey`) rotates both halves at once.
// Missing/blank → daemon emits the all-zero sentinel and refuses every
// connection; this is the safe default for `cargo check` on a dev laptop.

import java.util.Properties

plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "com.cloudorz.openmonitor.daemonrust"
    compileSdk = 37

    defaultConfig {
        minSdk = 29
        ndk {
            abiFilters.add("arm64-v8a")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    lint {
        abortOnError = true
        warningsAsErrors = true
        lintConfig = file("${rootDir}/lint.xml")
    }
}

// AGP 9.x dropped the legacy `AndroidLibrarySourceSet` interface that the
// Kotlin DSL `sourceSets.getByName("debug") { ... }` form used to cast through,
// so per-variant jniLibs has to go through the Variant API instead.
androidComponents {
    onVariants { variant ->
        val dir = layout.buildDirectory
            .dir("generated/jniLibs-${variant.buildType}")
            .get().asFile.absolutePath
        variant.sources.jniLibs?.addStaticSourceDirectory(dir)
    }
}

// --- Cargo build tasks (per variant) ---

val rustTarget = "aarch64-linux-android"
val abi = "arm64-v8a"
val profile = "release"   // Cargo profile — always optimised, independent of Android buildType
val apiLevel = 26

// Version + commit forwarded to Rust `build.rs` so the running daemon can
// report a matching version/commit for the app → daemon handshake diagnostic.
// Mirrors app/build.gradle.kts defaults so debug builds (no CI env) still
// produce a sensible value.
val buildVersionName: String = System.getenv("VERSION_NAME") ?: "0.0.1"
val buildGitCommit: String = providers.exec {
    commandLine("git", "rev-parse", "--short", "HEAD")
}.standardOutput.asText.get().trim()

// Read daemon handshake key from local.properties (same source the App side
// reads in app/build.gradle.kts). Empty when the file is missing or the
// property is unset — build.rs then emits the zero-byte sentinel.
val handshakeKey: String = run {
    val localProps = rootProject.file("local.properties")
    if (localProps.exists()) {
        val props = Properties()
        localProps.reader().use { reader -> props.load(reader) }
        props.getProperty("daemon.handshake.key") ?: ""
    } else ""
}

// Android Studio (GUI-launched Gradle) does not inherit shell PATH, so
// `~/.cargo/bin` is missing and `cargo`/`cargo-ndk` can't be resolved. Two
// things need fixing, both at configuration time (for config-cache safety):
//   1. Gradle's Exec resolves the executable against its own JVM PATH, so we
//      feed it cargo's absolute path directly.
//   2. The child cargo invocation still needs `cargo-ndk` on PATH, so we
//      prepend rustup's install dir to the task PATH env.
val cargoBinDir: String = "${System.getProperty("user.home")}/.cargo/bin"
val cargoExecutable: String = run {
    val candidate = File(cargoBinDir, "cargo")
    if (candidate.exists()) candidate.absolutePath else "cargo"
}
val cargoAwarePath: String = run {
    val sep = File.pathSeparator
    val current = System.getenv("PATH") ?: ""
    if (cargoBinDir in current.split(sep)) current
    else if (current.isEmpty()) cargoBinDir else "$cargoBinDir$sep$current"
}

val cargoOutDirDebug   = project.projectDir.resolve("target/android-debug/$rustTarget/$profile")
val cargoOutDirRelease = project.projectDir.resolve("target/android-release/$rustTarget/$profile")

val cargoBuildDebug = tasks.register<Exec>("cargoBuildDebug") {
    description = "Build Rust crate for Android ($rustTarget) — debug"
    group = "rust"
    workingDir(project.projectDir)

    val targetDir = project.projectDir.resolve("target/android-debug").absolutePath
    // Copy script-level vals to task-local vals so the doFirst closure does
    // not retain a reference to the script object (config-cache unfriendly).
    val versionName = buildVersionName
    val gitCommit = buildGitCommit
    val awarePath = cargoAwarePath
    val key = handshakeKey

    // Declare cargo's output binary so downstream Copy tasks fingerprint it
    // as an input. Without this, Copy runs UP-TO-DATE even after cargo rebuilds
    // (the old destination satisfies the snapshot). Combined with
    // `upToDateWhen { false }` so cargo always runs — cargo's own incremental
    // build skips work when nothing changed.
    outputs.file(cargoOutDirDebug.resolve("openmonitor-daemon"))
    outputs.upToDateWhen { false }

    doFirst {
        environment("OPENMONITOR_HANDSHAKE_KEY", key)
        environment("CARGO_TARGET_DIR", targetDir)
        environment("OPENMONITOR_VERSION", versionName)
        environment("OPENMONITOR_GIT_COMMIT", gitCommit)
        environment("PATH", awarePath)
    }

    commandLine(
        cargoExecutable, "ndk",
        "--target", rustTarget,
        "--platform", apiLevel.toString(),
        "--",
        "build", "--profile", profile,
    )
}

val cargoBuildRelease = tasks.register<Exec>("cargoBuildRelease") {
    description = "Build Rust crate for Android ($rustTarget) — release"
    group = "rust"
    workingDir(project.projectDir)

    val targetDir = project.projectDir.resolve("target/android-release").absolutePath
    val versionName = buildVersionName
    val gitCommit = buildGitCommit
    val awarePath = cargoAwarePath
    val key = handshakeKey

    outputs.file(cargoOutDirRelease.resolve("openmonitor-daemon"))
    outputs.upToDateWhen { false }

    doFirst {
        environment("OPENMONITOR_HANDSHAKE_KEY", key)
        environment("CARGO_TARGET_DIR", targetDir)
        environment("OPENMONITOR_VERSION", versionName)
        environment("OPENMONITOR_GIT_COMMIT", gitCommit)
        environment("PATH", awarePath)
    }

    commandLine(
        cargoExecutable, "ndk",
        "--target", rustTarget,
        "--platform", apiLevel.toString(),
        "--",
        "build", "--profile", profile,
    )
}

// --- Copy tasks (per variant) ---

val copyDaemonBinaryDebug = tasks.register<Copy>("copyDaemonBinaryDebug") {
    dependsOn(cargoBuildDebug)
    description = "Copy debug daemon binary into jniLibs"
    from(cargoOutDirDebug.resolve("openmonitor-daemon"))
    into(layout.buildDirectory.dir("generated/jniLibs-debug/$abi"))
    rename { "libopenmonitor-daemon.so" }
}

val copyDaemonBinaryRelease = tasks.register<Copy>("copyDaemonBinaryRelease") {
    dependsOn(cargoBuildRelease)
    description = "Copy release daemon binary into jniLibs"
    from(cargoOutDirRelease.resolve("openmonitor-daemon"))
    into(layout.buildDirectory.dir("generated/jniLibs-release/$abi"))
    rename { "libopenmonitor-daemon.so" }
}

afterEvaluate {
    tasks.named("preDebugBuild").configure { dependsOn(copyDaemonBinaryDebug) }
    tasks.named("preReleaseBuild").configure { dependsOn(copyDaemonBinaryRelease) }
}
