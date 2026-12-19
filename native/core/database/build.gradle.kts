plugins {
    alias(libs.plugins.kotlin.jvm)
    // E4 cache shapes (@Serializable) live in this module, not just :core:model.
    alias(libs.plugins.kotlin.serialization)
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    api(project(":core:model"))
    implementation(project(":core:network"))
    implementation(libs.sqlite.jdbc)
    implementation(libs.datastore.preferences.core)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.okhttp)
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
    testImplementation(libs.kotlin.test.junit5)
}

tasks.test {
    useJUnitPlatform()
}

tasks.register("testDebugUnitTest") {
    dependsOn(tasks.test)
}
