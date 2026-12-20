package com.tsf.music.core.mindbeat

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/**
 * G8 defensive-parse lock test (#11): when no baked row or artist/genre
 * prior exists, feature estimation is the neutral 0.5/0.5 default, never a
 * fabricated signal.
 */
class MindbeatDefensiveParseG8Test {

    @BeforeEach
    fun resetGlobals() {
        resetFeatureTableForTests()
        setLyricDeltaProvider(null)
    }

    @AfterEach
    fun tearDown() {
        resetFeatureTableForTests()
        setLyricDeltaProvider(null)
    }

    @Test
    @DisplayName("G8: missing features fall back to neutral 0.5 energy/valence default prior")
    fun g8MissingFeaturesNeutral() {
        val prior = priorEstimate(artist = null, genres = null)
        assertEquals(0.5, prior.energy)
        assertEquals(0.5, prior.valence)
        assertEquals(0.25, prior.confidence)
        assertEquals(FeatureSource.PRIOR, prior.source)

        val estimated = estimateFeatures(FeatureEstimateInput())
        assertEquals(0.5, estimated.energy)
        assertEquals(0.5, estimated.valence)
        assertEquals(TempoClass.MID, estimated.tempoClass)
        assertEquals(0.25, estimated.confidence)
    }
}
