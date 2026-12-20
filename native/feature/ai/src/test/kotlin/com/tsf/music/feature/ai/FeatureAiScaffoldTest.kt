package com.tsf.music.feature.ai

import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Proves the Part A scaffold compiles and runs inside the module-scoped Gradle
 * test gate (`:feature:ai:testDebugUnitTest`). This is a plumbing test only —
 * it deliberately does NOT reference any invariant ID.
 */
class FeatureAiScaffoldTest {

    @Test
    fun moduleScaffoldAnchorIsPresent() {
        assertTrue(FeatureAiScaffold.MODULE_SCAFFOLDED)
    }
}
