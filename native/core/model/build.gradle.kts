plugins {
    alias(libs.plugins.kotlin.jvm)
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    testImplementation(project(":core:testing"))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
    testImplementation(libs.kotlin.test.junit5)
}

tasks.test {
    useJUnitPlatform()
}

// CI runs `testDebugUnitTest` across the whole tree. Pure-JVM modules expose
// the same task name as Android modules so no suite can silently be skipped.
tasks.register("testDebugUnitTest") {
    dependsOn(tasks.test)
}
