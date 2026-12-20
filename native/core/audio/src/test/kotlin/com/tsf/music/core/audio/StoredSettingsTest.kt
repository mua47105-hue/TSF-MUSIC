package com.tsf.music.core.audio

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Red-team lock for the `tsf.store.v1` SharedPreferences type mismatch:
 * `TsfStore` persists JSON-encoded strings ("true"/"false"), so the audio
 * layer must parse those without ClassCastException and still honour legacy
 * Boolean literals and its documented defaults.
 */
class StoredSettingsTest {
    @Test
    fun parsesTsfStoreJsonStrings() {
        assertEquals(true, parseStoredBoolean("true", false))
        assertEquals(false, parseStoredBoolean("\"false\"", true))
        assertEquals(true, parseStoredBoolean("\"true\"", false))
    }

    @Test
    fun acceptsLegacyBooleansAndFallsBackHonestly() {
        assertEquals(false, parseStoredBoolean(false, true))
        assertEquals(true, parseStoredBoolean(true, false))
        assertEquals(true, parseStoredBoolean(null, true))
        assertEquals(false, parseStoredBoolean(null, false))
        assertEquals(true, parseStoredBoolean("not-a-bool", true))
        assertEquals(false, parseStoredBoolean(42, false))
    }
}
