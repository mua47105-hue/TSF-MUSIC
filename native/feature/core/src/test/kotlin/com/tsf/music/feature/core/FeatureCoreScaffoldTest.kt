package com.tsf.music.feature.core

import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Proves the Part A scaffold compiles and runs inside the module-scoped Gradle
 * test gate (`:feature:core:testDebugUnitTest`). This is a plumbing test only —
 * it deliberately does NOT reference any invariant ID.
 */
class FeatureCoreScaffoldTest {

    @Test
    fun moduleScaffoldAnchorIsPresent() {
        assertTrue(FeatureCoreScaffold.MODULE_SCAFFOLDED)
    }
}
