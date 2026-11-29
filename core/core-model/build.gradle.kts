plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "com.cloudorz.openmonitor.core.model"
    compileSdk = 37

    defaultConfig {
        minSdk = 29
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

dependencies {
    implementation(libs.coroutines.core)
    // CellularEvent.details is a free-form JsonObject so unknown daemon
    // fields surface to the UI without a schema migration.
    implementation(libs.kotlinx.serialization.json)
}
