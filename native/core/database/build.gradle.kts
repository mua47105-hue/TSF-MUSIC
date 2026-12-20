import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.library)
    // E4 cache shapes (@Serializable) live in this module, not just :core:model.
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "com.tsf.music.core.database"
    compileSdk = 37
    compileSdkMinor = 2

    defaultConfig {
        minSdk = 24
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    testOptions {
        // Robolectric needs real Android resources on the JVM test classpath.
        unitTests.isIncludeAndroidResources = true
        unitTests.all { it.useJUnitPlatform() }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

// P0 #3: real Android SQLite (SQLiteDatabase) in src/main; the desktop
// sqlite-jdbc backend is TEST-ONLY behind SqliteDrivers. No Room/DataStore
// declarations are kept unused (issue #3 acceptance criterion 3).
// #13 layering law: :core:database depends on :core:model only (never
// :core:network or any feature module). Shared caps and recording identity
// live in the pure model leaf; the database is the app's persistence edge.
dependencies {
    api(project(":core:model"))
    implementation(libs.okhttp)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.kotlinx.coroutines.core)
    testImplementation(libs.sqlite.jdbc)
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
    testImplementation(libs.kotlin.test.junit5)
    // Real Android SQLite lock test (P0 #3) — Robolectric runs JUnit4 via vintage.
    testImplementation(libs.junit4)
    testRuntimeOnly(libs.junit.vintage.engine)
    testImplementation(libs.robolectric)
}
