package com.desmond.ofd.backend

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VersionResolverTest {

    @Test fun newer_is_greater() {
        assertTrue(VersionResolver.compare(
            "PLK110_16.0.7.206(CN01)",
            "PLK110_16.0.5.702(CN01)",
        ) > 0)
    }

    @Test fun older_is_less() {
        assertTrue(VersionResolver.compare(
            "PLK110_16.0.5.701(CN01)",
            "PLK110_16.0.5.702(CN01)",
        ) < 0)
    }

    @Test fun equal_versions_match() {
        assertEquals(0, VersionResolver.compare(
            "PLK110_16.0.7.206(CN01)",
            "PLK110_16.0.7.206(CN01)",
        ))
    }

    @Test fun different_regional_tags_dont_break_compare() {
        // EX01 and CN01 should compare on the numeric body alone.
        assertEquals(0, VersionResolver.compare(
            "CPH2747_16.0.5.703(EX01)",
            "PLK110_16.0.5.703(CN01)",
        ))
    }

    @Test fun longer_tail_wins_when_prefix_equal() {
        // 16.0.5 == 16.0.5.0, so 16.0.5.1 > 16.0.5.
        assertTrue(VersionResolver.compare(
            "PLK110_16.0.5.1(CN01)",
            "PLK110_16.0.5(CN01)",
        ) > 0)
    }

    @Test fun pickNewer_returns_higher() {
        assertEquals(
            "PLK110_16.0.7.206(CN01)",
            VersionResolver.pickNewer(
                "PLK110_16.0.5.702(CN01)",
                "PLK110_16.0.7.206(CN01)",
            ),
        )
    }

    @Test fun pickNewer_handles_one_null() {
        val v = "PLK110_16.0.7.206(CN01)"
        assertEquals(v, VersionResolver.pickNewer(null, v))
        assertEquals(v, VersionResolver.pickNewer(v, null))
    }

    @Test fun pickNewer_both_null() {
        assertEquals(null, VersionResolver.pickNewer(null, null))
    }

    @Test fun unparseable_sorts_below_parseable() {
        assertTrue(VersionResolver.compare("garbage", "PLK110_16.0.7.206(CN01)") < 0)
        assertTrue(VersionResolver.compare("PLK110_16.0.7.206(CN01)", "garbage") > 0)
    }

    @Test fun unparseable_vs_unparseable_is_a_tie() {
        // Not string comparison: two versions we cannot parse are genuinely unrankable, and a
        // lexicographic guess would decide the winner for reasons unrelated to recency.
        // A tie hands the decision to backend precedence instead.
        assertEquals(0, VersionResolver.compare("aaa", "bbb"))
        assertEquals(0, VersionResolver.compare("xxx", "xxx"))
        assertEquals(0, VersionResolver.compare("NE2213_11_C.26", "NE2213_11_A.17"))
    }

    @Test fun parse_drops_prefix_and_suffix() {
        assertEquals(
            listOf(16, 0, 7, 206),
            VersionResolver.parse("PLK110_16.0.7.206(CN01)")?.toList(),
        )
    }

    @Test fun parse_returns_null_on_non_numeric_segments() {
        assertEquals(null, VersionResolver.parse("PLK110_alpha.beta(CN01)"))
    }

    @Test fun relation_tells_newer_same_and_older_builds_apart() {
        val installed = "CPH2797_17.0.1.200(EX01)"
        assertEquals(VersionRelation.NEWER, VersionResolver.relation("CPH2797_17.0.2.300(EX01)", installed))
        assertEquals(VersionRelation.SAME, VersionResolver.relation("CPH2797_17.0.1.200(EX01)", installed))
        assertEquals(VersionRelation.OLDER, VersionResolver.relation("CPH2797_17.0.0.100(EX01)", installed))
    }

    @Test fun relation_understands_a_test_build() {
        val testBuild = "RMX5210_17.0.0.31(SP01EX01)"
        assertEquals(VersionRelation.NEWER, VersionResolver.relation("RMX5210_17.0.2.300(EX01)", testBuild))
        assertEquals(VersionRelation.OLDER, VersionResolver.relation(testBuild, "RMX5210_17.0.2.300(EX01)"))
        assertEquals(VersionRelation.SAME, VersionResolver.relation(testBuild, testBuild))
    }

    @Test fun relation_is_unknown_unless_both_names_hold_a_version() {
        val current = "NE2213_16.0.5.703(EX01)"
        for (unreadable in listOf("NE2213_11_C.26", "HD1905_14_200306", "TP1A.220905.001", "", null)) {
            assertEquals("offered $unreadable", VersionRelation.UNKNOWN, VersionResolver.relation(unreadable, current))
            assertEquals("installed $unreadable", VersionRelation.UNKNOWN, VersionResolver.relation(current, unreadable))
        }
        assertEquals(VersionRelation.UNKNOWN, VersionResolver.relation("NE2213_11_C.26", "NE2213_11_C.26"))
    }

    @Test fun major_minor_compare_dominates_patch() {
        // 17.x > 16.x regardless of the rest.
        assertTrue(VersionResolver.compare(
            "PLK110_17.0.0.1(CN01)",
            "PLK110_16.0.7.206(CN01)",
        ) > 0)
    }
}
