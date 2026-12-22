// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.latin.tasta

import android.content.Context
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.ln

/**
 * Tasta: how often words and word pairs occur, counted in subtitles, to tell which of two look-alike words the
 * words around them want (I can't fond my -> find, have bene reading -> been, am fist la -> fost).
 *
 * The table (assets/pairs/<language>.txt, built by out/loop-scripts/build_pairs.py) has a line per word seen
 * 20 times or more: "word<TAB>count next1 count1 next2 count2 ...", pairs seen 20 times or more, the most common
 * first; the first line ("\u0001<TAB>total") holds the number of words counted. See [TastaMappedTable].
 */
object TastaPairs {
    private val table = TastaMappedTable("pairs")
    @Volatile private var appContext: Context? = null
    private val totals = ConcurrentHashMap<String, Double>()
    /** how much the pair count of a word weighs against the overall frequency of the next one */
    private const val SMOOTHING = 20000.0

    @JvmStatic
    fun init(context: Context) {
        appContext = context.applicationContext
    }

    /** start opening [language]'s table in the background, if not done */
    @JvmStatic
    fun prepare(language: String) {
        appContext?.let { table.prepare(it, language) }
    }

    fun isReady(language: String) = table.isReady(language)

    private fun total(language: String): Double? = totals[language]
        ?: table.get(language, "\u0001")?.trim()?.toDoubleOrNull()?.also { totals[language] = it }

    /** how often [word] was seen in [language] (0 if fewer than 20 times), or -1 if the table is not open */
    fun count(language: String, word: String): Long {
        if (!table.isReady(language)) return -1
        return table.leadingNumber(language, word.lowercase()) ?: 0
    }

    /**
     * how often [word] would follow [previous] in [language] if the two were unrelated, when that pair would have been
     * kept in [previous]'s line (above its rarest kept follower); 0 if not open or [previous] has no line
     */
    fun expectedPair(language: String, previous: String, word: String): Double {
        val total = total(language) ?: return 0.0
        val l = line(language, previous.lowercase()) ?: return 0.0
        val expected = l.count * ((table.leadingNumber(language, word.lowercase()) ?: 0) / total)
        val rarest = l.next.lastOrNull()?.second ?: 0
        return if (expected > rarest) expected else 0.0
    }

    /** how often [word] followed [previous] in [language] (0 if never or not open) */
    fun pairCount(language: String, previous: String, word: String): Long {
        if (!table.isReady(language)) return 0
        return table.numberAfter(language, previous.lowercase(), word.lowercase()) ?: 0
    }

    /** ln P([word] | [previous]) in [language], the pair count blended with how common the word is; null if not open */
    fun logProbability(language: String, previous: String?, word: String): Double? {
        val total = total(language) ?: return null
        val w = word.lowercase()
        val p = ((table.leadingNumber(language, w) ?: 0) + 0.5) / total
        if (previous == null) return ln(p)
        val prev = previous.lowercase()
        val count = table.leadingNumber(language, prev) ?: return ln(p)
        val pair = table.numberAfter(language, prev, w) ?: 0
        return ln((pair + SMOOTHING * p) / (count + SMOOTHING))
    }

    /** a word's line, parsed: its count and the words after it with their counts, most common first */
    class Line(val count: Long, val next: List<Pair<String, Int>>) {
        val byWord: Map<String, Int> by lazy { next.toMap() }
    }
    private val lines = object : LinkedHashMap<String, Line?>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Line?>?) = size > 8
    }

    /** [word]'s parsed line in [language] (kept for the last few words), or null if not in the table */
    fun line(language: String, word: String): Line? {
        val key = "$language\u0000$word"
        synchronized(lines) { if (lines.containsKey(key)) return lines[key] }
        val value = table.get(language, word)
        val parsed = value?.let { v ->
            val parts = v.split(' ')
            val count = parts[0].toLongOrNull() ?: return@let null
            Line(count, (0 until (parts.size - 1) / 2).mapNotNull { i -> parts[2 * i + 2].toIntOrNull()?.let { parts[2 * i + 1] to it } })
        }
        synchronized(lines) { lines[key] = parsed }
        return parsed
    }

    /** ln P([word] | [previous]) like [logProbability], with [previous]'s line from the cache (many words, one previous) */
    fun cachedLogProbability(languages: Collection<String>, previous: String, word: String): Double? {
        val w = word.lowercase()
        val prev = previous.lowercase()
        // each language counts as much as the previous word belongs to it (up to TastaTune.completionLanguageCap
        // less): a language that hardly knows the previous word would offer its most common words (dormit do ->
        // don't, not doar)
        val cap = TastaTune.completionLanguageCap.toDouble()
        val prevShare = if (cap <= 0.0) emptyMap() else languages.associateWith { language ->
            val total = total(language) ?: return@associateWith 0.0
            ln(((table.leadingNumber(language, prev) ?: 0) + 0.5) / total)
        }
        val bestShare = prevShare.values.maxOrNull() ?: 0.0
        return languages.mapNotNull { language ->
            val total = total(language) ?: return@mapNotNull null
            val p = ((table.leadingNumber(language, w) ?: 0) + 0.5) / total
            val weight = if (cap <= 0.0) 0.0 else maxOf(-cap, (prevShare[language] ?: 0.0) - bestShare)
            val l = line(language, prev) ?: return@mapNotNull ln(p) + weight
            ln(((l.byWord[w] ?: 0) + SMOOTHING * p) / (l.count + SMOOTHING)) + weight
        }.maxOrNull()
    }

    /** the language of [languages] where [word] is most common for its size, or null if none has it */
    fun mainLanguage(languages: Collection<String>, word: String): String? = languages
        .map { it to count(it, word).toDouble() / (total(it) ?: Double.MAX_VALUE) }
        .filter { it.second > 0 }.maxByOrNull { it.second }?.first

    /** the best of [logProbability] over [languages] (mixed typing: each pair in whichever language has it) */
    fun bestLogProbability(languages: Collection<String>, previous: String?, word: String): Double? =
        languages.mapNotNull { logProbability(it, previous, word) }.maxOrNull()
}
