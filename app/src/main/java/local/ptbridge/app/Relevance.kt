package local.ptbridge.app

import kotlin.math.ceil

/**
 * Relevance filtering for search results.
 *
 * Indexers partial-match aggressively: a search for one scene happily
 * returns other scenes that share a studio or a common word. The user
 * would rather see NO results than wrong ones — but release names are
 * never exactly the query either (dots, concatenated performer names,
 * quality tags), so exact matching is too strict. The middle ground is
 * term overlap:
 *
 *  - Query and title are normalized to term sets: lowercase, split on
 *    non-alphanumerics, quality/format stopwords dropped, numbers kept.
 *  - A query term matches a title if it equals a title token, appears
 *    inside the title with separators removed, or contains / is
 *    contained in a title token — so "lulu chu" matches "LuluChu…" and
 *    "luluchu" matches "Lulu.Chu…".
 *  - Keep rule: 1 query term must match; 2 terms must both match;
 *    3+ terms need at least ceil(70%) matched.
 *  - Function words (the, with, my, ...) are ignored so natural
 *    phrasing does not make an otherwise matching title irrelevant.
 *  - If a 3+ term query would otherwise return nothing, a limited
 *    fallback keeps the closest titles matching at least half the
 *    terms. One- and two-term searches never relax: no results still
 *    beats wrong results there.
 *  - Survivors sort by match ratio, then original indexer order.
 */
object Relevance {

    private val STOPWORDS = setOf(
        "xxx", "1080p", "720p", "480p", "2160p", "4k", "hevc", "x265",
        "x264", "h264", "h265", "mp4", "mkv", "avi", "wmv", "web",
        "webdl", "webrip", "bluray", "bdrip", "hd", "sd", "uhd",
        "proper", "repack", "internal",
        // Conservative function words only. Content words that happen
        // to be common in scene titles (cum, get, got, ...) stay.
        "the", "a", "an", "and", "or", "of", "to", "in", "on", "at",
        "by", "for", "with", "my", "me", "her", "his", "she", "he",
        "it", "is", "your", "you", "i", "im"
    )

    private val SPLIT_RE = Regex("[^a-z0-9]+")

    /** Normalized term set for a query or title (order preserved, deduped). */
    fun terms(text: String): List<String> {
        val seen = LinkedHashSet<String>()
        for (token in text.lowercase().split(SPLIT_RE)) {
            if (token.isNotEmpty() && token !in STOPWORDS) seen.add(token)
        }
        return seen.toList()
    }

    /** How many of [queryTerms] match [title]. */
    fun matchedCount(queryTerms: List<String>, title: String): Int {
        if (queryTerms.isEmpty()) return 0
        val titleTokens = terms(title)
        val titleSet = titleTokens.toHashSet()
        // Title with separators removed, for concatenated names:
        // "Lulu.Chu" -> "luluchu", "LuluChu" stays "luluchu".
        val joined = titleTokens.joinToString("")
        var matched = 0
        for (term in queryTerms) {
            if (termMatches(term, titleSet, titleTokens, joined)) matched++
        }
        return matched
    }

    private fun termMatches(
        term: String,
        titleSet: Set<String>,
        titleTokens: List<String>,
        joined: String
    ): Boolean {
        if (term in titleSet) return true
        // Substring of the separator-free title catches concatenated
        // performer names ("chu" inside "luluchu"). Short terms are
        // exact-only: "26" must not match inside "2026" or a hash.
        if (term.length >= 3 && joined.contains(term)) return true
        // Term contains a title token ("luluchu" vs tokens lulu/chu when
        // they are not adjacent), or a title token contains the term.
        // The contained side must be at least 3 chars to avoid noise.
        for (token in titleTokens) {
            if (token.length >= 3 && term.contains(token)) return true
            if (term.length >= 3 && token.contains(term)) return true
        }
        return false
    }

    /** Minimum matched terms for a query of [termCount] terms. */
    fun requiredMatches(termCount: Int): Int = when {
        termCount <= 0 -> 0
        termCount == 1 -> 1
        termCount == 2 -> 2
        else -> ceil(0.7 * termCount).toInt()
    }

    /** True when [title] is relevant enough for [queryTerms]. */
    fun keeps(queryTerms: List<String>, title: String): Boolean {
        if (queryTerms.isEmpty()) return true // nothing to judge against
        return matchedCount(queryTerms, title) >= requiredMatches(queryTerms.size)
    }

    data class Filtered<T>(
        val kept: List<T>,
        val dropped: List<T>,
        val queryTerms: List<String>,
        val fallbackUsed: Boolean = false
    )

    /**
     * Split [items] into kept/dropped for [query]. Kept items sort by
     * match ratio descending, then original order (stable). Dropped
     * items keep original order (for debug samples).
     */
    fun <T> filter(query: String, items: List<T>, titleOf: (T) -> String): Filtered<T> {
        val queryTerms = terms(query)
        if (queryTerms.isEmpty()) return Filtered(items, emptyList(), queryTerms)
        val required = requiredMatches(queryTerms.size)
        val kept = mutableListOf<Pair<T, Int>>()
        val dropped = mutableListOf<T>()
        for (item in items) {
            val matched = matchedCount(queryTerms, titleOf(item))
            if (matched >= required) kept.add(item to matched) else dropped.add(item)
        }
        if (kept.isNotEmpty() || queryTerms.size < 3) {
            val sorted = kept.sortedByDescending { it.second }.map { it.first }
            return Filtered(sorted, dropped, queryTerms)
        }
        // Zero-survivor fallback for longer, natural-language queries:
        // show only the closest half-or-better matches, capped, rather
        // than an empty source. This does not relax 1-2 term queries.
        val fallbackRequired = ceil(0.5 * queryTerms.size).toInt()
        val scored = items.map { it to matchedCount(queryTerms, titleOf(it)) }
        val fallback = scored
            .filter { it.second >= fallbackRequired }
            .sortedByDescending { it.second }
            .take(20)
        val fallbackItems = fallback.map { it.first }
        val fallbackSet = fallbackItems.toHashSet()
        return Filtered(
            fallbackItems,
            items.filter { it !in fallbackSet },
            queryTerms,
            fallbackUsed = fallbackItems.isNotEmpty()
        )
    }
}
