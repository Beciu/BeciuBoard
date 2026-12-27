// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.latin.tasta

import android.content.Context
import kotlin.math.exp
import kotlin.math.ln

/**
 * Tasta: how often a word starts a sentence (nu, ce, da; I, you, what), from subtitle lines
 * (out/loop-scripts/build_starts.py, assets/starts). Used to complete the first word.
 */
object TastaStarts {
    private const val TOTAL = "\u0001"
    private const val LEARN_DECAY = 0.93
    private val table = TastaMappedTable("starts")
    @Volatile private var appContext: Context? = null

    @JvmStatic
    fun init(context: Context) {
        appContext = context.applicationContext
    }

    // how often new sentences kept / changed the language, recent ones counting more; starts at a penalty of ln(6 / 0.8) = 2
    private var kept = 6.0
    private var changed = 0.8
    private var last: String? = null // the language at the start before this one
    private var newSentence = false // words were typed since the last start

    /**
     * A sentence is about to start, after words in [preferred]: learn whether the sentence that just ended kept the language
     * of the one before it. Judged by whole sentences: a first word alone is often a name or a word both languages have.
     */
    @Synchronized
    fun atStart(preferred: String?) {
        if (preferred == null || !newSentence && last != null) return
        newSentence = false
        val old = last
        last = preferred
        if (old == null) return
        kept = kept * LEARN_DECAY + if (preferred == old) 1 else 0
        changed = maxOf(changed * LEARN_DECAY + if (preferred == old) 0 else 1, 0.15)
    }

    /** the sentence went on after its first word */
    @Synchronized
    fun afterStart() {
        newSentence = true
    }

    /** what a first word in another language than the last words loses (ln): little for someone who keeps switching */
    @Synchronized
    fun otherLanguagePenalty(): Double =
        if (!TastaTune.startLearnSwitches) TastaTune.startOtherLanguage.toDouble()
        else ln(kept / changed).coerceIn(0.0, 3.0)

    fun prepare(language: String) {
        table.prepare(appContext ?: return, language)
    }

    /**
     * ln P([word] is typed with no word before it), the best over [languages]; null if no language has it.
     * [atStart]: at the start of a sentence, where the start counts apply too.
     * [preferred]: the language of the last words typed: a word of another one loses [penalty] ([otherLanguagePenalty]).
     */
    fun logProbability(languages: Collection<String>, preferred: String?, word: String, atStart: Boolean, penalty: Double): Double? {
        val w = word.lowercase()
        return languages.mapNotNull { language ->
            val anywhere = TastaPairs.logProbability(language, null, w)?.let { exp(it) }
            val total = if (atStart) table.leadingNumber(language, TOTAL) else null
            val p = if (total == null) anywhere ?: return@mapNotNull null else {
                val start = (table.leadingNumber(language, w) ?: 0L).toDouble() / total
                TastaTune.startAnywhereShare * (anywhere ?: 0.0) + (1 - TastaTune.startAnywhereShare) * start
            }
            if (p <= 0.0) null else ln(p) - if (preferred != null && language != preferred) penalty else 0.0
        }.maxOrNull()
    }
}
