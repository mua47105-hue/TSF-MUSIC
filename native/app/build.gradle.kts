import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.ksp)
}

val tsfVersionCode = (System.getenv("TSF_VERSION_CODE") ?: "50000").toIntOrNull() ?: 50000

android {
    namespace = "com.tsf.music"
    compileSdk = 37
    compileSdkMinor = 2

    defaultConfig {
        applicationId = "com.tsf.music"
        minSdk = 24
        targetSdk = 36
        versionCode = tsfVersionCode
        versionName = "6.0.0"
    }

    buildFeatures {
        compose = true
        // #83/F30: the release-build DI purity lock reads BUILD_TYPE to
        // prove which variant the release unit test really ran against.
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    testOptions {
        unitTests.isIncludeAndroidResources = true
        unitTests.all {
            it.useJUnitPlatform()
            it.systemProperty("tsf.app.dir", projectDir.absolutePath)
        }
    }

    signingConfigs {
        // v6.0.0 signed release path: CI decodes ANDROID_KEYSTORE_BASE64 to
        // ANDROID_KEYSTORE_PATH and passes the store/key passwords. Local
        // builds without the env stay unsigned (honest, never fake-signed).
        create("release") {
            val ksPath = System.getenv("ANDROID_KEYSTORE_PATH")
            if (ksPath != null) {
                storeFile = File(ksPath)
                storePassword = System.getenv("ANDROID_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("ANDROID_KEYSTORE_ALIAS")
                keyPassword = System.getenv("ANDROID_KEYSTORE_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            if (System.getenv("ANDROID_KEYSTORE_PATH") != null) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

// #83/F30 — AGP 9 only builds unit tests for the debug variant by default;
// the release-purity invariant explicitly demands a RELEASE-build unit
// test, so the release variant's unit test component is enabled here and
// CI runs :app:testReleaseUnitTest --tests "...F30_ReleasePurityLockTest".
androidComponents {
    beforeVariants(selector().withBuildType("release")) { variantBuilder ->
        // AGP 9 keeps the release unit-test component off by default; the
        // F30 release-purity invariant demands a RELEASE-build unit test,
        // so the unit-test HostTestBuilder is enabled for the release
        // variant (key: HostTestBuilder.UNIT_TEST_TYPE == "UnitTest").
        variantBuilder.hostTests[com.android.build.api.variant.HostTestBuilder.UNIT_TEST_TYPE]
            ?.enable = true
    }
}

dependencies {
    implementation(project(":core:model"))
    implementation(project(":core:designsystem"))
    // P0 #3: the shipped APK now contains real network + persistence code.
    implementation(project(":core:network"))
    implementation(project(":core:database"))
    implementation(project(":core:audio"))
    // #41 Focus Mode playlist picks use the baked-energy lookup (C31).
    implementation(project(":core:mindbeat"))
    implementation(libs.media3.common)
    // #37: MainActivity binds the PlaybackService MediaSession via a real
    // Media3 session controller (MediaController/SessionToken).
    implementation(libs.media3.session)
    // #32 direct test of PlaybackService.mindbeatProvider default seam.
    testImplementation(libs.media3.session)
    implementation(project(":core:search"))
    implementation(libs.kotlinx.serialization.json)
    implementation(project(":feature:core"))
    implementation(project(":feature:ai"))
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.foundation)
    implementation(libs.compose.foundation.layout)
    implementation(libs.compose.material3)
    implementation(libs.activity.compose)
    implementation(libs.navigation.compose)
    implementation(libs.lifecycle.runtime.compose)
    implementation(libs.lifecycle.runtime.ktx)
    implementation(libs.core.ktx)
    implementation(libs.compose.ui.tooling.preview)
    debugImplementation(libs.compose.ui.tooling)

    testImplementation(project(":core:testing"))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
    testImplementation(libs.kotlin.test.junit5)
    // Wave 7 (#17) Compose/Robolectric render integration lock on the vintage engine.
    testImplementation(platform(libs.compose.bom))
    testImplementation("androidx.compose.ui:ui-test-junit4")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
    testImplementation(libs.junit4)
    testRuntimeOnly(libs.junit.vintage.engine)
    testImplementation(libs.robolectric)

    // Real API-36 emulator instrumentation suite (opencode-tester.yml runs
    // connectedDebugAndroidTest when androidTest sources exist).
    androidTestImplementation(libs.androidx.test.core)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.rules)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(platform(libs.compose.bom))
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    androidTestImplementation(libs.media3.session)
}
