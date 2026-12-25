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
 * Choose the winning backend from [candidates] — pairs of backend and the version it reported,
 * given in precedence order. Newest version wins; a tie falls to the earlier entry.
 *
 * The tiebreak does real work rather than being a formality: both sources often report the same
 * version, and then precedence is what decides.
 */
fun pickWinner(candidates: List<Pair<BackendId, String>>): BackendId? {
    if (candidates.isEmpty()) return null
    return candidates
        .sortedBy { it.first.ordinal }
        .reduce { acc, candidate ->
            if (VersionResolver.compare(candidate.second, acc.second) > 0) candidate else acc
        }
        .first
}
