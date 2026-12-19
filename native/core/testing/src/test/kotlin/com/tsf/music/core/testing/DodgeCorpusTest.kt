package com.tsf.music.core.testing

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

class DodgeCorpusTest {
    @DisplayName("core-testing: dodge corpus produces the 12 locked variants")
    @Test
    fun twelveVariants() {
        val patterns = DodgeCorpus.of("fuck")
        assertEquals(12, patterns.size)
        assertEquals("fuck", patterns[0])
        assertEquals("feck", patterns[1])
        assertEquals("fuck", patterns[2])
        assertEquals("fuck", patterns[3])
        assertEquals("f.u.c.k", patterns[4])
        assertEquals("f_u_c_k", patterns[5])
        assertEquals("f-u-c-k", patterns[6])
        assertEquals("fuck!!", patterns[7])
        assertEquals("!!fuck", patterns[8])
        assertEquals("fuck song", patterns[9])
        assertEquals("song fuck", patterns[10])
        assertEquals("FUCK", patterns[11])
        assertTrue(DodgeCorpus.of("bhosdi").contains("b.h.o.s.d.i"))
        assertNotEquals(DodgeCorpus.of("fuck"), DodgeCorpus.of("bhosdi"))
    }
}
