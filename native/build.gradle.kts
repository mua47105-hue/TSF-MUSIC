// TSF Music v6.0.0 — Kotlin + Jetpack Compose + AndroidX Media3 native port.
// Version pins follow docs/native-port/WAVE0-REPORT.md §3 (verified 2026-12-19).
// KSP 2.3.16 is paired with Kotlin 2.5.0; the Wave 1 build applies KSP on :app
// to prove the pairing. If a future toolchain refuses it, align Kotlin/KSP to
// the newest compatible pair (fallback pin Kotlin 2.4.21, WAVE0-REPORT §8).
plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.kotlin.jvm) apply false
    // Kept on the build classpath (never applied): pins KGP 2.5.0 for AGP 9's
    // built-in Kotlin support instead of AGP's older transitive KGP.
    alias(libs.plugins.kotlin.android) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.kotlin.serialization) apply false
    alias(libs.plugins.ksp) apply false
}
