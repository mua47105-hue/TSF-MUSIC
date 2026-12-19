package com.tsf.music.core.testing

import java.util.Locale

/**
 * Shared lock-test fixtures (ported from `tests/ai/corpus.ts`).
 *
 * `DodgeCorpus` reproduces the deterministic 12-variant safety-filter attack
 * corpus for a blocked term (original, vowel-rotate, two leet maps, dot /
 * underscore / hyphen spacing, affixes, song phrases, uppercase).
 */
object DodgeCorpus {
    fun of(term: String): List<String> {
        val leet = { s: String, map: Map<Char, Char> ->
            s.map { ch -> map[ch] ?: ch }.joinToString("")
        }
        val vowelRotate = term.mapIndexed { index, ch ->
            if (ch in "aeiou") "aeiou"[index % 5] else ch
        }.joinToString("")
        return listOf(
            term,
            vowelRotate,
            leet(term, mapOf('a' to '4', 'e' to '3', 'i' to '1', 'o' to '0')),
            leet(term, mapOf('a' to '@', 'i' to '!')),
            term.toCharArray().joinToString("."),
            term.toCharArray().joinToString("_"),
            term.toCharArray().joinToString("-"),
            "$term!!",
            "!!$term",
            "$term song",
            "song $term",
            term.uppercase(Locale.ROOT),
        )
    }
}
