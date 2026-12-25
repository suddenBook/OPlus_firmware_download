package com.desmond.ofd.backend

/** How an offered build compares with the installed one. UNKNOWN when neither the names nor the OTA versions say. */
enum class VersionRelation { NEWER, SAME, OLDER, UNKNOWN }

/**
 * What a build is called: by its [name] on the screen, e.g. `PLK110_16.0.7.206(CN01)`, and by its [otaVersion] at
 * OPPO's update server, e.g. `PLK110_11.A.63_0630_202605061316`.
 */
data class BuildVersion(val name: String, val otaVersion: String? = null)

/**
 * Compares two OPPO/OnePlus firmware version names like
 *   `PLK110_16.0.7.206(CN01)`  vs  `PLK110_16.0.5.702(CN01)`.
 *
 *  - Drops everything after `(` (e.g. `(CN01)` / `(EX01)` / `(IN01)` regional tag).
 *  - Drops the leading `MODEL_` prefix (everything up to and including the first `_`).
 *  - Splits the remaining `16.0.7.206` on `.` and lex-compares as integers, with
 *    a longer tail winning ties (more granular ⇒ newer).
 *
 *  - Returns negative if `a < b`, positive if `a > b`, zero if equal.
 *  - Unparseable inputs sort below anything parseable; two unparseable inputs tie.
 */
object VersionResolver {

    fun compare(a: String?, b: String?): Int {
        val partsA = a?.let(::parse)
        val partsB = b?.let(::parse)
        return when {
            // Neither is a version we understand, so we genuinely cannot rank them. Reporting a
            // tie lets the caller fall back to backend precedence; a lexicographic guess would
            // silently promote whichever source happened to sort first.
            partsA == null && partsB == null -> 0
            partsA == null -> -1
            partsB == null -> 1
            else -> compareLists(partsA, partsB)
        }
    }

    /** Ranks two builds by [relation]. If that does not make one of them newer, a name with a version ranks higher. */
    fun compare(a: BuildVersion, b: BuildVersion): Int = when (relation(a, b)) {
        VersionRelation.NEWER -> 1
        VersionRelation.OLDER -> -1
        VersionRelation.SAME, VersionRelation.UNKNOWN -> compare(a.name, b.name)
    }

    /**
     * How the [offered] build relates to the [installed] one. An old-style name such as `NE2213_11_C.01` holds no
     * comparable version. Then the four-digit numbers in the OTA versions decide, which rise with every build of a
     * model. The letter in front of them does not count, because the phone and a catalog can give one build different ones.
     */
    fun relation(offered: BuildVersion, installed: BuildVersion): VersionRelation {
        if (offered.name == installed.name) return VersionRelation.SAME
        val byName = relation(offered.name, installed.name)
        if (byName != VersionRelation.UNKNOWN) return byName
        val (offeredModel, offeredNumber) = modelAndNumber(offered) ?: return VersionRelation.UNKNOWN
        val (installedModel, installedNumber) = modelAndNumber(installed) ?: return VersionRelation.UNKNOWN
        return if (offeredModel == installedModel) relationOf(offeredNumber.compareTo(installedNumber))
        else VersionRelation.UNKNOWN
    }

    /**
     * How the names of two builds relate. Unlike [compare], which always ranks, this answers UNKNOWN unless both parse,
     * because calling a build older for its name alone would be a guess.
     */
    fun relation(offered: String?, installed: String?): VersionRelation {
        val offeredParts = offered?.let(::parse) ?: return VersionRelation.UNKNOWN
        val installedParts = installed?.let(::parse) ?: return VersionRelation.UNKNOWN
        return relationOf(compareLists(offeredParts, installedParts))
    }

    private fun relationOf(order: Int): VersionRelation = when {
        order > 0 -> VersionRelation.NEWER
        order < 0 -> VersionRelation.OLDER
        else -> VersionRelation.SAME
    }

    /** `NE2213` and 1010 for a build with the OTA version `NE2213_11.C.01_1010_202205052223`. */
    private fun modelAndNumber(build: BuildVersion): Pair<String, Int>? =
        build.otaVersion?.trim()?.let(OTA_VERSION::find)?.destructured?.let { (model, number) -> model to number.toInt() }

    private val OTA_VERSION = Regex("""^([A-Z]+\d[A-Z0-9]*)_\d+\.[A-Z]+\.\d+_(\d{4})_\d{12}""")

    /** Returns the higher of `a`/`b`, or whichever is non-null if one's missing. */
    fun pickNewer(a: String?, b: String?): String? = when {
        a == null -> b
        b == null -> a
        compare(a, b) >= 0 -> a
        else -> b
    }

    /** Strip prefix + suffix and parse the numeric core into an `IntArray`. */
    internal fun parse(versionName: String): IntArray? {
        // "PLK110_16.0.7.206(CN01)" → "16.0.7.206"
        val core = versionName
            .substringBefore('(')
            .substringAfter('_', missingDelimiterValue = "")
            .trim()
        if (core.isEmpty()) return null
        val parts = core.split('.').map { it.toIntOrNull() ?: return null }
        return parts.toIntArray()
    }

    private fun compareLists(a: IntArray, b: IntArray): Int {
        val maxLen = maxOf(a.size, b.size)
        for (i in 0 until maxLen) {
            val pa = a.getOrElse(i) { 0 }
            val pb = b.getOrElse(i) { 0 }
            if (pa != pb) return pa.compareTo(pb)
        }
        // All compared parts equal: prefer the version with more granular components.
        return a.size.compareTo(b.size)
    }
}
