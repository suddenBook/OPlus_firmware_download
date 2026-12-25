package com.desmond.ofd.backend

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Precedence is realme-ota, then danielspringer. The two often report the same version, and then
 * the tiebreak is what actually decides the winner.
 */
class BackendPriorityTest {

    @Test fun a_tie_goes_to_realme_ota() {
        val v = BuildVersion("PLK110_16.0.9.400(CN01)")
        assertEquals(
            BackendId.REALME_OTA,
            pickWinner(listOf(BackendId.REALME_OTA to v, BackendId.DANIELSPRINGER to v)),
        )
    }

    @Test fun newest_beats_precedence() {
        assertEquals(
            BackendId.DANIELSPRINGER,
            pickWinner(
                listOf(
                    BackendId.REALME_OTA to BuildVersion("PLK110_16.0.9.400(CN01)"),
                    BackendId.DANIELSPRINGER to BuildVersion("PLK110_16.0.9.401(CN01)"),
                ),
            ),
        )
    }

    @Test fun input_order_does_not_change_the_outcome() {
        // Callers build this list from a map, so iteration order must not decide the winner.
        val v = BuildVersion("PLK110_16.0.9.400(CN01)")
        val scrambled = listOf(BackendId.DANIELSPRINGER to v, BackendId.REALME_OTA to v)
        assertEquals(BackendId.REALME_OTA, pickWinner(scrambled))
    }

    @Test fun both_unparseable_falls_to_precedence() {
        // Two versions we cannot rank must not be decided lexicographically — that would let
        // danielspringer outrank realme-ota for reasons unrelated to recency.
        assertEquals(
            BackendId.REALME_OTA,
            pickWinner(
                listOf(
                    BackendId.REALME_OTA to BuildVersion("aaa_unparseable"),
                    BackendId.DANIELSPRINGER to BuildVersion("zzz_unparseable"),
                ),
            ),
        )
    }

    @Test fun parseable_beats_unparseable_regardless_of_precedence() {
        assertEquals(
            BackendId.DANIELSPRINGER,
            pickWinner(
                listOf(
                    BackendId.REALME_OTA to BuildVersion("NE2213_11_C.26"),
                    BackendId.DANIELSPRINGER to BuildVersion("PLK110_16.0.9.400(CN01)"),
                ),
            ),
        )
    }

    @Test fun no_candidates_has_no_winner() {
        assertNull(pickWinner(emptyList()))
    }

    @Test fun single_candidate_wins() {
        assertEquals(
            BackendId.DANIELSPRINGER,
            pickWinner(listOf(BackendId.DANIELSPRINGER to BuildVersion("PLK110_16.0.9.400(CN01)"))),
        )
    }

    @Test fun declared_order_is_the_precedence_order() {
        // pickWinner sorts by ordinal, so the declaration order in the enum *is* the policy.
        assertEquals(listOf(BackendId.REALME_OTA, BackendId.DANIELSPRINGER), BackendId.entries.toList())
    }
}
