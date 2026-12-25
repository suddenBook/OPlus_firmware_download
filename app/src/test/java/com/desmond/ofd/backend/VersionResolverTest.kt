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

    @Test fun the_number_in_the_ota_version_decides_when_a_name_holds_no_version() {
        val android12 = BuildVersion("NE2213_11_A.13", "NE2213_11.A.13_0130_202204291651")
        val android13 = BuildVersion("NE2213_11_C.01", "NE2213_11.C.01_1010_202205052223")
        val oldStyle = BuildVersion("CPH2487_11_A.07", "CPH2487_11.A.07_0070_202301210005")
        val newStyle = BuildVersion("CPH2487_15.0.0.601(EX01)", "CPH2487_11.F.35_2350_202501261434")
        for ((newer, older) in listOf(android13 to android12, newStyle to oldStyle)) {
            assertEquals("$newer", VersionRelation.NEWER, VersionResolver.relation(newer, older))
            assertEquals("$older", VersionRelation.OLDER, VersionResolver.relation(older, newer))
            assertTrue("$newer", VersionResolver.compare(newer, older) > 0)
            assertTrue("$older", VersionResolver.compare(older, newer) < 0)
        }
    }

    @Test fun one_build_can_have_two_letters_in_its_ota_version() {
        val onThePhone = BuildVersion("", " CPH2797_11.C.34_1340_202610181150\n")
        val inTheCatalog = BuildVersion("CPH2797_11.A.34_1340_202610181151", "CPH2797_11.A.34_1340_202610181151")
        assertEquals(VersionRelation.SAME, VersionResolver.relation(inTheCatalog, onThePhone))
        assertEquals(0, VersionResolver.compare(inTheCatalog, onThePhone))
        // For a choice between the two a name with a version is worth more.
        assertTrue(VersionResolver.compare(BuildVersion("CPH2797_17.0.0.100(EX01)", inTheCatalog.otaVersion), onThePhone) > 0)
    }

    @Test fun names_that_hold_a_version_decide_whatever_the_ota_versions_say() {
        val newer = BuildVersion("PLK110_17.0.0.105(CN01)", "PLK110_11.A.00_0001_100000000000")
        val older = BuildVersion("PLK110_16.0.10.502(CN01)", "PLK110_11.A.75_0750_202609100021")
        assertEquals(VersionRelation.NEWER, VersionResolver.relation(newer, older))
        assertTrue(VersionResolver.compare(newer, older) > 0)
    }

    @Test fun builds_without_comparable_ota_versions_stay_unknown_unless_their_names_are_the_same() {
        val build = BuildVersion("NE2213_11_C.01", "NE2213_11.C.01_1010_202205052223")
        for (incomparable in listOf(
            null, "", "NE2213_11.A.13", "OnePlus7TOxygen_13.W.01_GLO_001_2003061944",
            // The numbers of another model say nothing about this one.
            "NE2211_11.A.13_0130_202204231357",
        )) {
            val other = BuildVersion("NE2213_11_A.13", incomparable)
            assertEquals("offered $incomparable", VersionRelation.UNKNOWN, VersionResolver.relation(other, build))
            assertEquals("installed $incomparable", VersionRelation.UNKNOWN, VersionResolver.relation(build, other))
            assertEquals("$incomparable", VersionRelation.SAME, VersionResolver.relation(build.copy(otaVersion = incomparable), build))
        }
    }

    @Test fun major_minor_compare_dominates_patch() {
        // 17.x > 16.x regardless of the rest.
        assertTrue(VersionResolver.compare(
            "PLK110_17.0.0.1(CN01)",
            "PLK110_16.0.7.206(CN01)",
        ) > 0)
    }
}
