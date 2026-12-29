// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.latin.tasta

import android.content.Context

/**
 * Tasta: Romanian words that exist with a final "a" and a final "ă" (fața = the face, față = a face; clipa / clipă).
 * Someone who never types diacritics types "a" for both, so the keyboard picks the form from:
 *  - how common each form is,
 *  - how much the previous word favours one (o clipă, această echipă; cu mașina),
 *  - how often the form follows that exact word,
 *  - the next word, once it is typed (fața ta, mașina mea): see [TastaPrevFix].
 * Numbers come from subtitles (out/loop-scripts/finala build_stats.py + build_table.py), log odds x 100 in
 * assets/finala/ro.txt, weights fitted on the dev sentences.
 */
object TastaFinalA {
    private const val LANGUAGE = "ro"
    private val table = TastaMappedTable("finala")
    @Volatile private var appContext: Context? = null

    @JvmStatic
    fun init(context: Context) {
        appContext = context.applicationContext
        table.prepare(context.applicationContext, LANGUAGE)
    }

    private fun value(key: String) = table.get(LANGUAGE, key)?.toIntOrNull()

    /**
     * log odds (x 100) that [word] (ending in a or ă) should end in ă, after [previous] (null at the start of a
     * sentence) and before [next] (null if not typed yet); null if the word does not exist in both forms.
     * [atEnd]: the word ends the sentence (pe stradă., la poză.): how much more often each form ends one.
     */
    fun logOdds(word: String, previous: String?, next: String?, atEnd: Boolean = false): Int? {
        val w = word.lowercase()
        if (w.length < 3 || (w.last() != 'a' && w.last() != 'ă')) return null
        val stem = w.dropLast(1)
        val prior = value("P $stem") ?: return null
        var score = prior.toFloat()
        if (previous == null) score += TastaTune.finalABos * 100
        else {
            val p = previous.lowercase()
            val leftWeight = if (next == null) TastaTune.finalALeft else TastaTune.finalALeftWithNext
            score += leftWeight * (value("L $p") ?: 0)
            score += TastaTune.finalAPair * (value("B $p $stem") ?: 0)
        }
        if (next != null) score += TastaTune.finalARight * (value("R ${next.lowercase()}") ?: 0)
        if (atEnd) score += TastaTune.finalAEnd * (value("E $stem") ?: 0)
        return score.toInt()
    }

    /**
     * ln (x 100) of how often the short word [form] (să, s-a, l-a) stands before words that end like [next], by the last
     * four letters or else three (tasteze, pășunat): out/loop-scripts/suf1.py, "S " keys. Null if unknown.
     */
    fun beforeEnding(form: String, next: String): Int? {
        val n = TastaText.strip(next.lowercase())
        if (n.length < 4) return null
        return value("S $form ${n.takeLast(4)}") ?: value("S $form ${n.takeLast(3)}")
    }

    /**
     * The first look, at the space or before a comma, the next word unknown: log odds (x 100) that [word] should end
     * in ă. Fitted like [secondLook] (out/loop-scripts/fa6.py, "V " keys): 2044 wrong of 28000 instead of 2467.
     */
    fun firstLook(word: String, previous: String?): Int? {
        val w = word.lowercase()
        if (w.length < 3 || (w.last() != 'a' && w.last() != 'ă') || !TastaPairs.isReady(LANGUAGE)) return null
        val stem = w.dropLast(1)
        val prior = (value("P $stem") ?: return null) / 100.0
        val p = previous?.lowercase()
        var score = 0.143 + 0.957 * prior
        if (p == null) score += -1.220 + 0.893 * prior
        else {
            val countA = TastaPairs.count(LANGUAGE, stem + "a").coerceAtLeast(20)
            val countA2 = TastaPairs.count(LANGUAGE, stem + "ă").coerceAtLeast(20)
            score += (0.605 * (value("L $p") ?: 0) + 0.827 * (value("B $p $stem") ?: 0)) / 100
            score += 0.132 * kotlin.math.ln((TastaPairs.pairCount(LANGUAGE, p, stem + "ă") * 1e4 / countA2 + 3)
                / (TastaPairs.pairCount(LANGUAGE, p, stem + "a") * 1e4 / countA + 3))
        }
        val l = p ?: "^"
        for (clue in arrayOf("l3:" + l.takeLast(3), "l2:" + l.takeLast(2), "l1:" + l.takeLast(1), "l:$l",
                "s2:" + stem.takeLast(2), "s3:" + stem.takeLast(3)))
            score += (value("V $clue") ?: 0) / 1000.0
        return (score * 100).toInt()
    }

    /**
     * The second look, once the next word is typed ([next] null: the word ends the sentence): log odds (x 100) that
     * [word] should end in ă. A logistic regression over 27000 such words of Tatoeba sentences outside the test sets
     * (out/loop-scripts/fa3.py): the numbers of [logOdds], the counts of both forms next to each neighbour, and small
     * weights ("W " keys) for the neighbours, their endings, and the ending of the word itself. Null if unknown.
     */
    fun secondLook(word: String, previous: String?, next: String?): Int? {
        val w = word.lowercase()
        if (w.length < 3 || (w.last() != 'a' && w.last() != 'ă') || !TastaPairs.isReady(LANGUAGE)) return null
        val stem = w.dropLast(1)
        val prior = (value("P $stem") ?: return null) / 100.0
        val p = previous?.lowercase()
        val n = next?.lowercase()
        val countA = TastaPairs.count(LANGUAGE, stem + "a").coerceAtLeast(20)
        val countA2 = TastaPairs.count(LANGUAGE, stem + "ă").coerceAtLeast(20)
        /** how much more often ă than a is seen with a neighbour, each per 10000 uses of its form */
        fun ratio(withA2: Long, withA: Long) =
            kotlin.math.ln((withA2 * 1e4 / countA2 + 3) / (withA * 1e4 / countA + 3))
        var score = 0.385 + 0.865 * prior
        if (p == null) score += -0.908 + 0.710 * prior
        else {
            val left = value("L $p")
            score += if (left == null) -0.117 else 0.739 * left / 100
            score += 0.716 * (value("B $p $stem") ?: 0) / 100
            score += 0.143 * ratio(TastaPairs.pairCount(LANGUAGE, p, stem + "ă"), TastaPairs.pairCount(LANGUAGE, p, stem + "a"))
        }
        if (n == null) score += 0.211 + 0.526 * (value("E $stem") ?: 0) / 100
        else {
            val right = value("R $n")
            score += if (right == null) -0.107 else 0.706 * right / 100
            score += 0.431 * ratio(TastaPairs.pairCount(LANGUAGE, stem + "ă", n), TastaPairs.pairCount(LANGUAGE, stem + "a", n))
        }
        val l = p ?: "^"
        val r = n ?: "$"
        for (clue in arrayOf("l2:" + l.takeLast(2), "l1:" + l.takeLast(1), "r2:" + r.takeLast(2), "r1:" + r.takeLast(1), "l:$l", "r:$r",
                "s2:" + stem.takeLast(2), "s3:" + stem.takeLast(3), "pr:" + (if (l.length <= 4) l else "~") + "_" + r.takeLast(1)))
            score += (value("W $clue") ?: 0) / 1000.0
        return (score * 100).toInt()
    }

    /**
     * log odds (x 100) to add for the next word, from how often each form of a common word (aceasta / această) is
     * followed by it in the subtitle pairs (această carte, aceasta este); 0 when the counts are thin, the word is
     * not common, or the previous word clearly says the opposite (o primă încercare).
     */
    fun nextPairOdds(word: String, previous: String?, next: String): Int {
        if (!TastaTune.finalAPairs || !TastaPairs.isReady(LANGUAGE)) return 0
        val stem = word.lowercase().dropLast(1)
        val formA = stem + "a"
        val formA2 = stem + "ă"
        if (TastaPairs.count(LANGUAGE, formA) + TastaPairs.count(LANGUAGE, formA2) < TastaTune.finalAPairsCommon) return 0
        val n = next.lowercase()
        val a = TastaPairs.pairCount(LANGUAGE, formA, n)
        val b = TastaPairs.pairCount(LANGUAGE, formA2, n)
        if (maxOf(a, b) < TastaTune.finalAPairsMin) return 0
        val cap = TastaTune.finalAPairsCap.toDouble()
        val term = (100 * kotlin.math.ln((b + 1.0) / (a + 1.0))).coerceIn(-cap, cap)
        if (previous != null) {
            val p = previous.lowercase()
            val left = TastaTune.finalALeftWithNext * (value("L $p") ?: 0) + TastaTune.finalAPair * (value("B $p $stem") ?: 0)
            if (kotlin.math.abs(left) >= TastaTune.finalAPairsStrongLeft && left * term < 0) return 0
        }
        return term.toInt()
    }
}
