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

/**
 * Write a fresh random `daemon.handshake.key=<64 hex>` line into
 * [file] (`local.properties`), replacing any previous value or appending
 * if missing.
 */
fun writeHandshakeKey(file: java.io.File): String {
    val bytes = ByteArray(32).also { java.security.SecureRandom().nextBytes(it) }
    val hex = bytes.joinToString("") { "%02x".format(it) }
    val keyLine = "daemon.handshake.key=$hex"
    if (file.exists()) {
        var replaced = false
        val updated = file.readLines().map { line ->
            if (line.startsWith("daemon.handshake.key=")) {
                replaced = true
                keyLine
            } else line
        }.toMutableList()
        if (!replaced) updated += keyLine
        // writeLines() does not append a final \n, so be explicit.
        file.writeText(updated.joinToString("\n") + "\n")
    } else {
        file.writeText("$keyLine\n")
    }
    return hex
}

// A fresh checkout has no handshake key, and a daemon built without one
// rejects every connection. Generate one on first configuration so both the
// app (BuildConfig) and the daemon (build.rs) pick up the same random key.
// CI release builds provide their own key via local.properties beforehand.
run {
    val localProps = rootProject.file("local.properties")
    val existing = if (localProps.exists()) {
        java.util.Properties().apply { localProps.reader().use { load(it) } }
            .getProperty("daemon.handshake.key").orEmpty()
    } else ""
    if (existing.length != 64) {
        writeHandshakeKey(localProps)
        logger.lifecycle("Generated daemon.handshake.key in ${localProps.name}")
    }
}

/**
 * Rotate the daemon ↔ app HMAC handshake key. Generates 32 bytes from
 * SecureRandom, writes the lowercase hex form to `local.properties` as
 * `daemon.handshake.key=<hex>` (replacing any previous line, or appending
 * if missing), and stops there.
 *
 * The first configuration of a fresh checkout generates a key automatically
 * (see above); run this task to rotate it, e.g. when you suspect a key leak.
 * After this task the next `./gradlew :app:assembleDebug` (or
 * release) will rebuild both the daemon binary (cargo cache invalidated by
 * `cargo:rerun-if-env-changed=OPENMONITOR_HANDSHAKE_KEY`) and the app
 * BuildConfig with the new key. `MonitorLauncher` will detect the
 * mismatch against any still-running stale daemon and self-heal by
 * killing + respawning it.
 */
tasks.register("rotateHandshakeKey") {
    group = "openmonitor"
    description = "Generate a new daemon.handshake.key in local.properties"
    notCompatibleWithConfigurationCache("writes to source file local.properties")
    // Capture the path at configuration time so the doLast closure does not
    // hold a reference to the Project (config-cache unfriendly).
    val localPropsPath = rootProject.file("local.properties").absolutePath
    doLast {
        val file = java.io.File(localPropsPath)
        writeHandshakeKey(file)
        println("rotated daemon.handshake.key (32 bytes / 64 hex chars) → ${file.path}")
    }
}
