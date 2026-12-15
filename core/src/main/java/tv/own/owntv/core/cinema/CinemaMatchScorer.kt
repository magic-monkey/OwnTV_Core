package tv.own.owntv.core.cinema

import kotlin.math.abs

/**
 * Fuzzy confidence that a TMDB search hit is the title a card's file names refer to.
 *
 * Cleaned titles differ from TMDB's by punctuation, spacing, a subtitle or a yearly re-release.
 * The score rewards an exact or compact match, tolerates extra words, and uses the year as a nudge
 * rather than a gate: a wrong year must not hide the right film, and same-name remakes are ranked
 * with the card's own year first.
 */
object CinemaMatchScorer {

    fun score(query: String, queryYear: Int?, title: String, originalTitle: String?, year: Int?): Double {
        if (query.isBlank()) return 0.0
        var score = maxOf(similarity(query, title), originalTitle?.let { similarity(query, it) } ?: 0.0)
        if (queryYear != null && year != null) {
            score += when (abs(queryYear - year)) {
                0 -> 0.15
                1 -> 0.0
                else -> -0.35
            }
        }
        return score.coerceIn(0.0, 1.0)
    }

    fun similarity(query: String, candidate: String): Double {
        val q = query.lowercase().trim()
        val t = candidate.lowercase().trim()
        if (q.isEmpty() || t.isEmpty()) return 0.0
        if (q == t) return 1.0
        if (t.contains(q) || q.contains(t)) return 0.78
        val tokens = jaccard(q, t)
        val cq = compact(q)
        val ct = compact(t)
        if (cq.isNotEmpty() && ct.isNotEmpty()) {
            if (cq == ct) return 0.95
            if (ct.contains(cq) || cq.contains(ct)) return maxOf(tokens, 0.8)
            // Bigrams forgive word order, a missing subtitle and a dropped sequel number
            // ("流浪地球2" vs "流浪地球") where whole-word overlap sees nothing at all.
            return maxOf(tokens, dice(cq, ct) * 0.85)
        }
        return tokens
    }

    private fun jaccard(a: String, b: String): Double {
        val left = a.split(SPACE).filter { it.isNotBlank() }.toSet()
        val right = b.split(SPACE).filter { it.isNotBlank() }.toSet()
        if (left.isEmpty() || right.isEmpty()) return 0.0
        val common = left.intersect(right).size.toDouble()
        return common / (left.size + right.size - common)
    }

    private fun dice(a: String, b: String): Double {
        if (a.length < 2 || b.length < 2) return 0.0
        val left = bigrams(a)
        val right = bigrams(b)
        if (left.isEmpty() || right.isEmpty()) return 0.0
        val common = left.entries.sumOf { (gram, count) -> minOf(count, right[gram] ?: 0) }
        return 2.0 * common / (a.length - 1 + b.length - 1)
    }

    private fun bigrams(value: String): Map<String, Int> {
        val out = HashMap<String, Int>()
        for (i in 0 until value.length - 1) {
            val gram = value.substring(i, i + 2)
            out[gram] = (out[gram] ?: 0) + 1
        }
        return out
    }

    /** Lowercase letters and digits only, so "Spider-Man: No Way Home" and "spider man no way home" agree. */
    private fun compact(value: String): String = buildString {
        for (c in value) if (c.isLetterOrDigit()) append(c)
    }

    private val SPACE = Regex("""\s+""")
}
