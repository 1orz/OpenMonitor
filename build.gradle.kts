plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.ksp) apply false
    alias(libs.plugins.hilt) apply false
    alias(libs.plugins.room) apply false
    alias(libs.plugins.kotlin.serialization) apply false
    // rust-android-gradle 0.9.6 incompatible with AGP 9.x; cargo tasks are manual in daemon-rust.
    // alias(libs.plugins.rust.android) apply false
}

// Apply the project-wide Compose stability configuration to every module that
// uses the Kotlin Compose Compiler plugin. Without this each Compose module
// would see core-model `data class`es as Unstable (because of `List<>` fields),
// defeating skip and forcing full re-traversal of the UI tree on every snapshot.
subprojects {
    plugins.withId("org.jetbrains.kotlin.plugin.compose") {
        extensions.configure<org.jetbrains.kotlin.compose.compiler.gradle.ComposeCompilerGradlePluginExtension> {
            stabilityConfigurationFiles.add(
                rootProject.layout.projectDirectory.file("compose_compiler_config.conf")
            )
        }
    }
}

// Release signing inputs, shared by :app (its `release` signingConfig) and
// :daemon-rust (which bakes the matching certificate SHA-256 into the daemon
// as the only app identity it trusts — see daemon-rust/src/auth.rs). Only
// set when a keystore and its password are provided (KEYSTORE_PATH /
// STORE_PASSWORD env, as set by CI); otherwise null and release/alpha builds
// fall back to the debug keystore so forks and contributors can still build
// every variant.
extra["openmonitor.releaseSigning"] = run {
    val keystore = file(System.getenv("KEYSTORE_PATH") ?: "${rootDir}/release.jks")
    val storePassword: String? = System.getenv("STORE_PASSWORD")
    if (keystore.exists() && !storePassword.isNullOrEmpty()) {
        mapOf(
            "storeFile" to keystore.absolutePath,
            "storePassword" to storePassword,
            "keyAlias" to (System.getenv("KEY_ALIAS") ?: "opmonitor"),
            "keyPassword" to (System.getenv("KEY_PASSWORD") ?: storePassword),
        )
    } else {
        null
    }
}
