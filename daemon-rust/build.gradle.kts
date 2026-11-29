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
// ── Expected app signer (KernelSU-style app identity, no shared secret) ──
//
// The daemon only trusts the app's uid after the installed APK's signing
// certificate matches a SHA-256 baked in at build time through the
// OPENMONITOR_SIGNER_SHA256 env var (see src/auth.rs, build.rs). The digest
// is public — `apksigner verify --print-certs` shows it — so nothing here is
// secret. Each cargo variant gets the certificate its app variant is signed
// with:
//
//   debug   → the AGP debug keystore. `android.signingConfigs.debug` of this
//             library resolves to the same default keystore
//             (~/.android/debug.keystore) the app's debug build uses.
//   release → the release keystore from the root project's shared
//             `openmonitor.releaseSigning` inputs (KEYSTORE_PATH /
//             STORE_PASSWORD / KEY_ALIAS env, see root build.gradle.kts), or
//             the debug keystore when those are absent — exactly mirroring
//             app/build.gradle.kts. The app's `alpha` build type consumes
//             this release daemon and is signed the same way.
//
// Forks therefore just work with whatever keystore they sign with. If the APK
// is (re-)signed outside Gradle, set OPENMONITOR_SIGNER_SHA256 (env) or the
// Gradle property `openmonitor.signerSha256` to the final certificate's
// SHA-256 (comma-separated list during a key rotation); that overrides the
// keystore lookup for every variant.
//
// The keystore is read when the cargo task runs, after `:app:validateSigning*`
// has created a missing debug keystore (fresh CI runner), not at
// configuration time. A plain `cargo build` without the env var yields a
// daemon that rejects the app (fail closed) and says so in its log.

import java.security.KeyStore
import java.security.MessageDigest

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
// report a matching version/commit in `auth_ok` / `auth_fail` (stale-daemon check).
// Mirrors app/build.gradle.kts defaults so debug builds (no CI env) still
// produce a sensible value.
val buildVersionName: String = System.getenv("VERSION_NAME") ?: "0.0.1"
val buildGitCommit: String = providers.exec {
    commandLine("git", "rev-parse", "--short", "HEAD")
}.standardOutput.asText.get().trim()

// Keystore inputs (path, store password, alias) per Android build type, used
// to compute the expected app signer. See the header comment.
val debugSigning = android.signingConfigs.findByName("debug")
val debugSigningInputs: List<String> = listOf(
    (debugSigning?.storeFile ?: File(System.getProperty("user.home"), ".android/debug.keystore")).absolutePath,
    debugSigning?.storePassword ?: "android",
    debugSigning?.keyAlias ?: "AndroidDebugKey",
)
@Suppress("UNCHECKED_CAST")
val releaseSigning = rootProject.extra["openmonitor.releaseSigning"] as Map<String, String>?
val signingInputs: Map<String, List<String>> = mapOf(
    "debug" to debugSigningInputs,
    "release" to (
        releaseSigning?.let { listOf(it.getValue("storeFile"), it.getValue("storePassword"), it.getValue("keyAlias")) }
            ?: debugSigningInputs
        ),
)
val signerOverride: String = providers.environmentVariable("OPENMONITOR_SIGNER_SHA256")
    .orElse(providers.gradleProperty("openmonitor.signerSha256"))
    .getOrElse("")
    .trim()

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

// One cargo build + jniLibs copy per Android build type. Separate target dirs
// keep the debug and release daemons (different expected signers) apart.
listOf("Debug", "Release").forEach { variant ->
    val buildType = variant.lowercase()
    val cargoOutDir = project.projectDir.resolve("target/android-$buildType/$rustTarget/$profile")

    val cargoBuild = tasks.register<Exec>("cargoBuild$variant") {
        description = "Build Rust crate for Android ($rustTarget) — $buildType"
        group = "rust"
        workingDir(project.projectDir)

        val targetDir = project.projectDir.resolve("target/android-$buildType").absolutePath
        // Copy script-level vals to task-local vals so the doFirst closure does
        // not retain a reference to the script object (config-cache unfriendly).
        val versionName = buildVersionName
        val gitCommit = buildGitCommit
        val awarePath = cargoAwarePath
        val signing = signingInputs.getValue(buildType)
        val override = signerOverride

        // AGP creates a missing default debug keystore here; read it after.
        if (override.isEmpty()) dependsOn(":app:validateSigning$variant")

        // Declare cargo's output binary so downstream Copy tasks fingerprint it
        // as an input. Without this, Copy runs UP-TO-DATE even after cargo rebuilds
        // (the old destination satisfies the snapshot). Combined with
        // `upToDateWhen { false }` so cargo always runs — cargo's own incremental
        // build skips work when nothing changed.
        outputs.file(cargoOutDir.resolve("openmonitor-daemon"))
        outputs.upToDateWhen { false }

        doFirst {
            val signerSha256 = override.ifEmpty {
                val (storePath, storePassword, alias) = signing
                val storeFile = File(storePath)
                val keyStore = listOf(KeyStore.getDefaultType(), "PKCS12", "JKS").distinct()
                    .firstNotNullOfOrNull { type ->
                        runCatching {
                            KeyStore.getInstance(type).apply {
                                storeFile.inputStream().use { load(it, storePassword.toCharArray()) }
                            }
                        }.getOrNull()
                    }
                    ?: throw GradleException("daemon-rust: cannot open keystore $storePath to derive the expected app signer")
                val cert = keyStore.getCertificate(alias)
                    ?: throw GradleException("daemon-rust: no certificate for alias '$alias' in $storePath")
                MessageDigest.getInstance("SHA-256").digest(cert.encoded)
                    .joinToString("") { "%02x".format(it) }
            }
            logger.lifecycle("daemon-rust ($buildType): expected app signer sha256 = $signerSha256")
            environment("OPENMONITOR_SIGNER_SHA256", signerSha256)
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

    val copyDaemonBinary = tasks.register<Copy>("copyDaemonBinary$variant") {
        dependsOn(cargoBuild)
        description = "Copy $buildType daemon binary into jniLibs"
        from(cargoOutDir.resolve("openmonitor-daemon"))
        into(layout.buildDirectory.dir("generated/jniLibs-$buildType/$abi"))
        rename { "libopenmonitor-daemon.so" }
    }

    afterEvaluate {
        tasks.named("pre${variant}Build").configure { dependsOn(copyDaemonBinary) }
    }
}
