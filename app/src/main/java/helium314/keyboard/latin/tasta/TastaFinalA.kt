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
     */
    fun logOdds(word: String, previous: String?, next: String?): Int? {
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
        return score.toInt()
    }
}
