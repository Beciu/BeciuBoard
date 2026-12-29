// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.latin.tasta

import kotlin.math.abs
import kotlin.math.ln

/**
 * Tasta: one score for a correction from everything known about it: the decoder's score, how common the word is, how well
 * it follows the previous word, its language, and which slips turn it into what was typed.
 * The weights are a conditional logit fitted on 1093 typo corrections of the development sentences
 * (out/loop-scripts/rerank4.py); used by Suggest.tastaBestCorrection.
 */
object TastaChannel {
    private val ROWS = arrayOf("qwertyuiop", "asdfghjkl", "zxcvbnm")
    private val ROW_START = floatArrayOf(0f, 0.5f, 1.5f)

    // counts of: a neighbour key, any other key, a letter left out, one too many, one doubled, two swapped
    private const val NEAR = 0
    private const val FAR = 1
    private const val MISSING = 2
    private const val EXTRA = 3
    private const val DOUBLED = 4
    private const val SWAP = 5
    private val COST = floatArrayOf(1f, 2.6f, 1.3f, 1.6f, 0.7f, 1.1f)

    fun near(a: Char, b: Char): Boolean {
        val ra = ROWS.indexOfFirst { a in it }
        val rb = ROWS.indexOfFirst { b in it }
        if (ra < 0 || rb < 0 || abs(ra - rb) > 1) return false
        return abs(ROWS[ra].indexOf(a) + ROW_START[ra] - ROWS[rb].indexOf(b) - ROW_START[rb]) <= 1.1f
    }

    /** letters only, without diacritics */
    fun key(word: String): String = TastaText.strip(word.lowercase()).replace("-", "").replace("'", "")

    private class Cell(val cost: Float, val slips: IntArray)

    /** the cheapest slips that turn [word] into [typed] (both as [key]), counted by kind */
    fun slips(typed: String, word: String): IntArray {
        val n = typed.length
        val m = word.length
        val d = Array(n + 1) { arrayOfNulls<Cell>(m + 1) }
        d[0][0] = Cell(0f, IntArray(6))
        fun step(i: Int, j: Int, from: Cell?, slip: Int) {
            if (from == null) return
            val cost = from.cost + if (slip < 0) 0f else COST[slip]
            val old = d[i][j]
            if (old != null && cost >= old.cost) return
            d[i][j] = Cell(cost, if (slip < 0) from.slips else from.slips.copyOf().also { it[slip]++ })
        }
        for (i in 0..n) for (j in 0..m) {
            if (i > 0 && j > 0) step(i, j, d[i - 1][j - 1],
                if (typed[i - 1] == word[j - 1]) -1 else if (near(typed[i - 1], word[j - 1])) NEAR else FAR)
            if (j > 0) step(i, j, d[i][j - 1], MISSING)
            if (i > 0) step(i, j, d[i - 1][j], if (i > 1 && typed[i - 1] == typed[i - 2]) DOUBLED else EXTRA)
            if (i > 1 && j > 1 && typed[i - 1] == word[j - 2] && typed[i - 2] == word[j - 1] && typed[i - 1] != typed[i - 2])
                step(i, j, d[i - 2][j - 2], SWAP)
        }
        return d[n][m]!!.slips
    }

    /** [word] has exactly the letters of [typed] (both as [key]), more than two neighbours swapped */
    fun isScrambled(typed: String, word: String): Boolean {
        if (typed.length != word.length || typed.toCharArray().sorted() != word.toCharArray().sorted()) return false
        val different = typed.indices.filter { typed[it] != word[it] }
        return different.size > 2 || different.size == 2 && different[1] - different[0] > 1
    }

    /**
     * How likely [word] was meant by [typed], on a log scale; null if the word counts are not open.
     * [first]: it is the correction so far. [otherLanguage]: its language is not the one being typed.
     */
    fun score(typed: String, word: String, decoderScore: Int, first: Boolean, otherLanguage: Boolean,
            languages: Collection<String>, previous: String?): Float? {
        val common = TastaPairs.bestLogProbability(languages, null, word) ?: return null
        val context = if (previous == null) 0.0 else (TastaPairs.cachedLogProbability(languages, previous, word) ?: return null) - common
        val slips = slips(key(typed), key(word))
        return (if (first) 1.358f else 0f) + 0.931f * ln(maxOf(decoderScore, 1) / 1e5f) + 0.472f * common.toFloat() +
            0.748f * context.toFloat() - (if (otherLanguage) 1.132f else 0f) -
            2.277f * slips[NEAR] - 4.472f * slips[FAR] - 0.782f * slips[MISSING] - 3.248f * slips[EXTRA] + 0.480f * slips[SWAP]
    }

    /** how much less evidence is enough for [word] when [typed] has two letters swapped or one typed twice */
    fun clearSlip(typed: String, word: String): Float {
        val t = key(typed)
        val k = key(word)
        if (t.isEmpty() || k.isEmpty()) return 0f
        val slips = slips(t, k)
        return if (slips[SWAP] > 0) TastaTune.realWordSwapEasier else if (slips[DOUBLED] > 0) TastaTune.realWordDoubledEasier else 0f
    }

    /**
     * How likely [word] was meant by [typed], which is a word itself (lat: last?), on a log scale, from how common [word]
     * is and how it fits the words around it ([left], [right]: null at the edge of a sentence); null if the counts are
     * not open. [asTyped]: [word] is what was typed, otherwise a word one slip away. A conditional logit fitted on
     * simulated typing over 7000 sentences outside every test set (out/loop-scripts/realword8.py).
     */
    fun realWordScore(typed: String, word: String, asTyped: Boolean, languages: Collection<String>, left: String?, right: String?,
                      atMost: Boolean = false): Double? {
        val common = TastaPairs.bestLogProbability(languages, null, word) ?: return null
        val main = TastaPairs.mainLanguage(languages, word)
        val fitsLeft = if (left == null) 0.0 else (TastaPairs.cachedLogProbability(languages, left, word) ?: return null) - common
        val fitsRight = if (right == null) 0.0 else ((if (atMost) TastaPairs.mostLogProbability(languages, word, right)
            else TastaPairs.cachedLogProbability(languages, word, right)) ?: return null) -
            (TastaPairs.bestLogProbability(languages, null, right) ?: return null)
        var score = 1.066 * common + 1.061 * fitsLeft + 0.873 * fitsRight
        if (left != null && main != TastaPairs.mainLanguage(languages, left)) score += 0.224
        if (right != null && main != TastaPairs.mainLanguage(languages, right)) score -= 0.689
        if (asTyped) {
            // what was typed needs less support from its own frequency and neighbours, and more trust once seen next to one
            // of them (the ban on: not bank)
            val seen = languages.any { l -> left != null && TastaPairs.pairCount(l, left, word) > 0 || right != null && TastaPairs.pairCount(l, word, right) > 0 }
            return score + 4.127 - 0.211 * common - 0.221 * fitsLeft - 0.081 * fitsRight + if (seen) 0.828 else 0.0
        }
        val t = key(typed)
        val k = key(word)
        if (t.isEmpty() || k.isEmpty()) return null
        val slips = slips(t, k)
        score += 1.559 * slips[NEAR] - 4.797 * slips[FAR] + 1.909 * slips[MISSING] - 4.762 * slips[EXTRA] +
            1.160 * slips[DOUBLED] + 2.190 * slips[SWAP]
        if (t[0] != k[0]) score -= 0.319
        val short = if (t.length < k.length) t else k
        val long = if (t.length < k.length) k else t
        if (long == short + "s") score -= 0.198
        val ends = "aeiou"
        if (long.length == short.length + 1 && long.startsWith(short) && long.last() in ends
            || long.length == short.length && long.dropLast(1) == short.dropLast(1) && long.last() in ends && short.last() in ends) score += 0.001
        return score
    }

    /**
     * How well [word], one of the spellings of the same letters (îl / i-l, ție / ți-e), fits between [left] and [right] (null
     * at the edge of a sentence), on a log scale; null if the counts are not open. [shown]: the keyboard put it there.
     * [asTyped]: exactly what was typed. A conditional logit fitted on device runs (out/loop-scripts/variants2.py).
     */
    fun spellingScore(word: String, shown: Boolean, asTyped: Boolean, languages: Collection<String>, left: String?, right: String?): Double? {
        val common = TastaPairs.bestLogProbability(languages, null, word) ?: return null
        val main = TastaPairs.mainLanguage(languages, word)
        var score = 0.866 * common
        if (left != null) {
            score += 0.580 * ((TastaPairs.cachedLogProbability(languages, left, word) ?: return null) - common)
            if (main != TastaPairs.mainLanguage(languages, left)) score -= 0.376
        }
        if (right != null) {
            val rightCommon = TastaPairs.bestLogProbability(languages, null, right) ?: return null
            score += 0.804 * ((TastaPairs.cachedLogProbability(languages, word, right) ?: return null) - rightCommon)
            if (main != TastaPairs.mainLanguage(languages, right)) score -= 0.794
        }
        if (shown) score += 1.744 + (if (left == null) 0.080 else 0.0) + (if (right == null) -0.460 else 0.0)
        if (asTyped) score -= 0.788
        if ('-' in word) score -= 1.074
        return score
    }
}
