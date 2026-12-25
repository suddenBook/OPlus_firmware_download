package com.desmond.ofd.backend

/**
 * The firmware backends, declared in precedence order.
 *
 * Order is load-bearing: when both sources report the same version the earlier one wins. An enum
 * rather than string constants, because these values double as identity ("which one won?") and a
 * typo in a string would silently break the winner highlight.
 */
enum class BackendId {
    REALME_OTA,
    DANIELSPRINGER,
}

/**
 * Whether the build [versionName], e.g. `PLK110_17.0.2.301(CN01)`, is for the model [modelCode], e.g.
 * `PLK110`. Every source is asked about that model only, but none is trusted to answer about it: a
 * package for another model can leave the phone unusable.
 */
fun isForModel(versionName: String, modelCode: String): Boolean = versionName.startsWith("${modelCode}_")

/**
 * Choose the winning backend from [candidates] — pairs of backend and the build it reported,
 * given in precedence order. Newest version wins; a tie falls to the earlier entry.
 *
 * The tiebreak does real work rather than being a formality: both sources often report the same
 * version, and then precedence is what decides.
 */
fun pickWinner(candidates: List<Pair<BackendId, BuildVersion>>): BackendId? {
    if (candidates.isEmpty()) return null
    return candidates
        .sortedBy { it.first.ordinal }
        .reduce { acc, candidate ->
            if (VersionResolver.compare(candidate.second, acc.second) > 0) candidate else acc
        }
        .first
}
