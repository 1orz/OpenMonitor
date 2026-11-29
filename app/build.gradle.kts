import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.ksp)
    alias(libs.plugins.hilt)
    alias(libs.plugins.kotlin.serialization)
    id("kotlin-parcelize")
}

val featureKeyAttestation = providers.gradleProperty("feature.keyAttestation").orNull?.toBoolean() != false

// Kotlin 2.4.0 emits class-metadata version 2.4.0, but the newest released
// Hilt/Dagger (2.59.2) bundles kotlin-metadata-jvm 2.2.20, whose strict reader
// caps at 2.3.0 — so the Hilt aggregating javac task (hiltJavaCompileRelease)
// throws "Provided Metadata instance has version 2.4.0…". Force the metadata
// reader forward to 2.4.0 (ships with Kotlin 2.4.0) so it can read our own
// compiled classes. Drop this once Hilt ships Kotlin 2.4.0 support.
configurations.all {
    resolutionStrategy {
        force("org.jetbrains.kotlin:kotlin-metadata-jvm:2.4.21")
    }
}

android {
    namespace = "com.cloudorz.openmonitor"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.cloudorz.openmonitor"
        minSdk = 29
        targetSdk = 36

        // versionName from CI env (tag) or fallback
        versionName = System.getenv("VERSION_NAME") ?: "0.0.1"
        // versionCode from CI env or fallback; tag v1.2.3 → 10203
        versionCode = (System.getenv("VERSION_CODE") ?: "1").toInt()

        ndk {
            abiFilters += listOf("armeabi-v7a", "arm64-v8a")
        }

        externalNativeBuild {
            cmake {
                arguments += listOf("-DANDROID_STL=c++_static")
            }
        }
    }

    splits {
        abi {
            isEnable = true
            reset()
            include("arm64-v8a", "armeabi-v7a")
            isUniversalApk = true
        }
    }

    externalNativeBuild {
        cmake {
            path("src/main/cpp/CMakeLists.txt")
        }
    }

    packaging {
        jniLibs {
            // Force extraction of native libs so daemon binary is executable from nativeLibraryDir
            useLegacyPackaging = true
        }
        resources {
            excludes += "**"
        }
    }

    androidResources {
        generateLocaleConfig = true
    }

    // Release signing is only configured when a keystore and its password are
    // provided (KEYSTORE_PATH / STORE_PASSWORD env, as set by CI). Without them
    // release/alpha builds fall back to the debug keystore so forks and
    // contributors can still build every variant.
    val releaseKeystore = file(System.getenv("KEYSTORE_PATH") ?: "${rootProject.projectDir}/release.jks")
    val releaseStorePassword: String? = System.getenv("STORE_PASSWORD")
    val hasReleaseSigning = releaseKeystore.exists() && !releaseStorePassword.isNullOrEmpty()

    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                storeFile = releaseKeystore
                storePassword = releaseStorePassword
                keyAlias = System.getenv("KEY_ALIAS") ?: "opmonitor"
                keyPassword = System.getenv("KEY_PASSWORD") ?: releaseStorePassword
            }
        }
    }

    buildTypes {
        debug {
            versionNameSuffix = "-debug"
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            vcsInfo.include = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = if (hasReleaseSigning) {
                signingConfigs.getByName("release")
            } else {
                signingConfigs.getByName("debug")
            }
        }
        create("alpha") {
            initWith(getByName("release"))
            // No versionNameSuffix: alpha CI already injects VERSION_NAME like
            // "0.0.5-alpha.1" from the tag. Adding "-alpha" here would produce
            // "0.0.5-alpha.1-alpha".
            matchingFallbacks += listOf("release")
        }
    }

    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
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

    buildFeatures {
        compose = true
        buildConfig = true
    }

    sourceSets {
        getByName("main") {
            val variantDir = if (featureKeyAttestation) "src/withKeyAttestation/java"
                else "src/withoutKeyAttestation/java"
            java.directories.add(variantDir)
            kotlin.directories.add(variantDir)
        }
    }

    defaultConfig {
        val gitCommit = providers.exec {
            commandLine("git", "rev-parse", "--short", "HEAD")
        }.standardOutput.asText.get().trim()
        buildConfigField("String", "GIT_COMMIT", "\"$gitCommit\"")

        val localProps = rootProject.file("local.properties")
        val daemonHandshakeKey = if (localProps.exists()) {
            val p = Properties()
            localProps.reader().use { reader -> p.load(reader) }
            p.getProperty("daemon.handshake.key") ?: ""
        } else ""
        buildConfigField("String", "DAEMON_HANDSHAKE_KEY", "\"$daemonHandshakeKey\"")
    }
}

dependencies {
    implementation(project(":core:core-common"))
    implementation(project(":core:core-model"))
    implementation(project(":core:core-data"))
    implementation(project(":core:core-database"))
    implementation(project(":core:core-ui"))
    implementation(project(":core:core-daemon-api"))
    implementation(project(":daemon-rust"))
    implementation(project(":feature:feature-overview"))
    implementation(project(":feature:feature-battery"))
    implementation(project(":feature:feature-fps"))
    implementation(project(":feature:feature-process"))
    implementation(project(":feature:feature-cpu"))
    implementation(project(":feature:feature-float"))
    implementation(project(":feature:feature-hardware"))
    implementation(project(":feature:feature-signal"))
    implementation(project(":feature:feature-signaling"))
    implementation(project(":feature:feature-events"))
    if (featureKeyAttestation) {
        implementation(project(":feature:feature-key-attestation"))
    }
    implementation(project(":service"))

    implementation(libs.shizuku.api)
    implementation(libs.shizuku.provider)
    implementation(libs.hiddenApiBypass)
    compileOnly(project(":core:core-hidden-api-stub"))

    implementation(libs.core.ktx)
    implementation(libs.appcompat)
    implementation(libs.activity.compose)

    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.ui.graphics)
    implementation(libs.compose.ui.tooling.preview)
    implementation(libs.compose.material3)
    implementation(libs.compose.material.icons)
    implementation(libs.compose.foundation)

    implementation(libs.material.kolor)

    implementation(libs.navigation3.runtime)
    implementation(libs.lifecycle.viewmodel.navigation3)
    implementation(libs.navigationevent.compose)
    implementation(libs.navigation3.ui)

    implementation(libs.lifecycle.runtime.ktx)
    implementation(libs.lifecycle.runtime.compose)
    implementation(libs.lifecycle.viewmodel.compose)

    implementation(libs.hilt.android)
    ksp(libs.hilt.compiler)
    implementation(libs.hilt.navigation.compose)

    implementation(libs.work.runtime.ktx)
    implementation(libs.hilt.work)
    ksp(libs.hilt.work.compiler)

    implementation(libs.libsu.core)
    implementation(libs.markdown.renderer.m3)

    testImplementation(libs.junit)
    testImplementation(libs.coroutines.test)

    debugImplementation(libs.compose.ui.tooling)
}
