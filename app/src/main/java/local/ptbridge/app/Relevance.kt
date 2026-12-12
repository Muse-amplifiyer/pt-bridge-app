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
 *    Terms are Unicode-aware: accented Latin, Cyrillic, CJK etc. all
 *    count as letters. Long CJK runs (no spaces to split on) are
 *    chunked into short pieces so a query chunk can substring-match
 *    inside a release title instead of requiring one huge exact run.
 *  - A query term matches a title if it equals a title token, appears
 *    inside the title with separators removed, or contains / is
 *    contained in a title token — so "lulu chu" matches "LuluChu…" and
 *    "luluchu" matches "Lulu.Chu…".
 *  - Keep rule: 1 query term must match; 2 terms must both match;
 *    3+ terms need at least ceil(70%) matched.
 *  - Function words (the, with, my, ...) are ignored so natural
 *    phrasing does not make an otherwise matching title irrelevant.
 *  - "web" is a content word ("Love is in the web"), not a quality
 *    tag: only the WEB-DL/WEBRip tag shapes are stripped, before
 *    tokenizing, so a query term "web" matches a title word "web"
 *    but never the WEB-DL tag on an unrelated release.
 *  - If a 3+ term query would otherwise return nothing, a limited
 *    fallback keeps the closest titles matching at least half the
 *    terms. One- and two-term searches never relax: no results still
 *    beats wrong results there.
 *  - Survivors sort by match ratio, then original indexer order.
 */
object Relevance {

    private val STOPWORDS = setOf(
        "xxx", "1080p", "720p", "480p", "2160p", "4k", "hevc", "x265",
        "x264", "h264", "h265", "mp4", "mkv", "avi", "wmv",
        "webdl", "webrip", "bluray", "bdrip", "hd", "sd", "uhd",
        "proper", "repack", "internal",
        // Conservative function words only. Content words that happen
        // to be common in scene titles (cum, get, got, ...) stay.
        "the", "a", "an", "and", "or", "of", "to", "in", "on", "at",
        "by", "for", "with", "my", "me", "her", "his", "she", "he",
        "it", "is", "your", "you", "i", "im"
    )

    /** CJK scripts write without spaces; each character carries a
     *  word's worth of meaning, so runs need chunking (below) and
     *  shorter substring matches are safe. */
    fun isCjk(c: Char): Boolean {
        val code = c.code
        return code in 0x4E00..0x9FFF ||   // CJK Unified Ideographs
            code in 0x3400..0x4DBF ||      // Extension A
            code in 0x3040..0x309F ||      // Hiragana
            code in 0x30A0..0x30FF ||      // Katakana
            code in 0xAC00..0xD7AF ||      // Hangul syllables
            code in 0xF900..0xFAFF         // Compatibility ideographs
    }

    private const val CJK_CHUNK = 4

    /**
     * Normalized term set for a query or title (order preserved,
     * deduped). Splits on anything that is not a Unicode letter or
     * digit; a run mixing CJK and non-CJK is split at the script
     * boundary, and CJK runs longer than [CJK_CHUNK] are chunked.
     */
    /** WEB-DL / WEBRip quality tags in any separator shape. */
    private val WEB_TAG = Regex("(?i)\\bweb[-._ ]?(dl|rip)\\b")

    fun terms(text: String): List<String> {
        val seen = LinkedHashSet<String>()
        val run = StringBuilder()
        var runCjk: Boolean? = null

        fun flush() {
            if (run.isEmpty()) return
            val token = run.toString()
            run.setLength(0)
            if (runCjk == true && token.length > CJK_CHUNK) {
                var i = 0
                while (i < token.length) {
                    val end = minOf(i + CJK_CHUNK, token.length)
                    // Avoid a 1-char tail chunk: fold it into the
                    // previous chunk instead.
                    val adjusted =
                        if (token.length - end == 1) token.length else end
                    val chunk = token.substring(i, adjusted)
                    if (chunk !in STOPWORDS) seen.add(chunk)
                    i = adjusted
                }
            } else if (token !in STOPWORDS) {
                seen.add(token)
            }
            runCjk = null
        }

        for (c in WEB_TAG.replace(text, " ").lowercase()) {
            if (!c.isLetterOrDigit()) {
                flush()
                continue
            }
            val cjk = isCjk(c)
            if (runCjk != null && runCjk != cjk) flush()
            runCjk = cjk
            run.append(c)
        }
        flush()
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
        // performer names ("chu" inside "luluchu") and CJK chunks
        // inside a longer run. Short Latin terms are exact-only:
        // "26" must not match inside "2026" or a hash. Two CJK
        // characters already carry enough meaning to substring-match.
        val minSubstring = if (term.any { isCjk(it) }) 2 else 3
        if (term.length >= minSubstring && joined.contains(term)) return true
        // Term contains a title token ("luluchu" vs tokens lulu/chu when
        // they are not adjacent), or a title token contains the term.
        // The contained side must be long enough to avoid noise.
        for (token in titleTokens) {
            val tokenMin = if (token.any { isCjk(it) }) 2 else 3
            if (token.length >= tokenMin && term.contains(token)) return true
            if (term.length >= minSubstring && token.contains(term)) return true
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
