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
