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
    private val table = TastaMappedTable("pairs", indexLines = true) // lines of up to 130 KB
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

    // how often a word was seen: asked for the same few words many times per key (each a search of the table)
    private val leadingCache = object : LinkedHashMap<String, Long>(1024, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>?) = size > 4096
    }

    /** the count at the start of [word]'s line in [language], or null if it has no line */
    private fun leading(language: String, word: String): Long? {
        val key = "$language\u0000$word"
        synchronized(leadingCache) { leadingCache[key]?.let { return if (it < 0) null else it } }
        if (!table.isReady(language)) return null
        val value = table.leadingNumber(language, word)
        synchronized(leadingCache) { leadingCache[key] = value ?: -1L }
        return value
    }

    private fun total(language: String): Double? = totals[language]
        ?: table.get(language, "\u0001")?.trim()?.toDoubleOrNull()?.also { totals[language] = it }

    /** how often [word] was seen in [language] (0 if fewer than 20 times), or -1 if the table is not open */
    fun count(language: String, word: String): Long {
        if (!table.isReady(language)) return -1
        return leading(language, word.lowercase()) ?: 0
    }

    /**
     * how often [word] would follow [previous] in [language] if the two were unrelated, when that pair would have been
     * kept in [previous]'s line (above its rarest kept follower); 0 if not open or [previous] has no line
     */
    fun expectedPair(language: String, previous: String, word: String): Double {
        val total = total(language) ?: return 0.0
        val l = line(language, previous.lowercase()) ?: return 0.0
        val expected = l.count * ((leading(language, word.lowercase()) ?: 0) / total)
        val rarest = l.rarest
        return if (expected > rarest) expected else 0.0
    }

    /** how often [word] followed [previous] in [language] (0 if never or not open) */
    fun pairCount(language: String, previous: String, word: String): Long {
        if (!table.isReady(language)) return 0
        return line(language, previous.lowercase())?.countOf(word.lowercase())?.toLong() ?: 0
    }

    /** ln P([word] | [previous]) in [language], the pair count blended with how common the word is; null if not open */
    fun logProbability(language: String, previous: String?, word: String): Double? {
        val total = total(language) ?: return null
        val w = word.lowercase()
        val p = ((leading(language, w) ?: 0) + 0.5) / total
        if (previous == null) return ln(p)
        val prev = previous.lowercase()
        // the previous word's line is parsed once and kept: common words have lines of up to 130 KB (de), too long
        // to search again for every candidate on every key
        val l = line(language, prev) ?: return ln(p)
        val pair = l.countOf(w) ?: 0
        return ln((pair + SMOOTHING * p) / (l.count + SMOOTHING))
    }

    /**
     * a word's line: its count and the words after it with their counts, most common first ("count w1 n1 w2 n2 ...").
     * Kept as bytes: common words have up to 20000 followers (de), too many to turn into objects on every new word.
     * [countOf] uses a hash index of the followers, built on first use with one pass over the bytes.
     */
    class Line(private val bytes: ByteArray, val count: Long) {
        private val index: LongArray by lazy { buildIndex() } // open addressing: [hash, count] pairs

        /** the count stored after [word], or null if [word] is not in the line */
        fun countOf(word: String): Int? {
            val idx = index
            val key = word.toByteArray(Charsets.UTF_8)
            val h = hash(key, 0, key.size)
            val slots = idx.size / 2
            var i = (h.toInt() and Int.MAX_VALUE) % slots
            while (true) {
                val k = idx[2 * i]
                if (k == 0L) return null
                if (k == h) return idx[2 * i + 1].toInt()
                i = (i + 1) % slots
            }
        }

        /** the count of the last (rarest) follower, 0 if none */
        val rarest: Int by lazy {
            var end = bytes.size
            while (end > 0 && bytes[end - 1] == SPACE) end--
            var start = end
            while (start > 0 && bytes[start - 1] != SPACE) start--
            // a line with no followers has only its count
            if (start == 0) 0 else number(start, end) ?: 0
        }

        /** the followers in order, most common first, until [action] returns false; [firstChar] (lowercase ASCII)
         *  skips followers that start with another ASCII letter without making strings of them */
        fun forEachNext(firstChar: Char? = null, action: (String, Int) -> Boolean) {
            var pos = skipToken(0)
            while (pos < bytes.size) {
                val ws = pos
                val we = tokenEnd(ws)
                val ns = we + 1
                if (ns >= bytes.size) return
                val ne = tokenEnd(ns)
                pos = ne + 1
                val n = number(ns, ne) ?: continue
                val b = bytes[ws].toInt()
                if (firstChar != null && b >= 0 && b.toChar().lowercaseChar() != firstChar) continue
                if (!action(String(bytes, ws, we - ws, Charsets.UTF_8), n)) return
            }
        }

        /** the first [n] followers */
        fun top(n: Int): List<Pair<String, Int>> {
            val out = ArrayList<Pair<String, Int>>(n)
            if (n > 0) forEachNext { w, c -> out.add(w to c); out.size < n }
            return out
        }

        private fun tokenEnd(start: Int): Int {
            var p = start
            while (p < bytes.size && bytes[p] != SPACE) p++
            return p
        }

        private fun skipToken(start: Int): Int = tokenEnd(start) + 1

        private fun number(start: Int, end: Int): Int? {
            if (start >= end) return null
            var n = 0L
            for (p in start until end) {
                val d = bytes[p] - '0'.code.toByte()
                if (d < 0 || d > 9) return null
                n = n * 10 + d
            }
            return if (n > Int.MAX_VALUE) null else n.toInt()
        }

        private fun buildIndex(): LongArray {
            val t0 = TastaPerf.start()
            try { return buildIndexTimed() } finally { TastaPerf.end("pairs-index", t0) }
        }

        private fun buildIndexTimed(): LongArray {
            var tokens = 0
            for (b in bytes) if (b == SPACE) tokens++
            var slots = 16
            while (slots < tokens + 8) slots *= 2 // tokens / 2 followers: at most half full
            val idx = LongArray(2 * slots)
            var pos = skipToken(0)
            while (pos < bytes.size) {
                val ws = pos
                val we = tokenEnd(ws)
                val ns = we + 1
                if (ns >= bytes.size) break
                val ne = tokenEnd(ns)
                pos = ne + 1
                val n = number(ns, ne) ?: continue
                val h = hash(bytes, ws, we)
                var i = (h.toInt() and Int.MAX_VALUE) % slots
                while (idx[2 * i] != 0L && idx[2 * i] != h) i = (i + 1) % slots
                if (idx[2 * i] == 0L) { idx[2 * i] = h; idx[2 * i + 1] = n.toLong() } // the first occurrence counts
            }
            return idx
        }

        companion object {
            private const val SPACE = ' '.code.toByte()

            /** FNV-1a, 64 bits, never 0 (0 marks an empty slot) */
            fun hash(b: ByteArray, start: Int, end: Int): Long {
                var h = -0x340d631b7bdddcdbL
                for (p in start until end) { h = h xor (b[p].toLong() and 0xff); h *= 0x100000001b3L }
                return if (h == 0L) 1L else h
            }
        }
    }
    private val lines = object : LinkedHashMap<String, Line?>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Line?>?) = size > 96
    }

    /** [word]'s parsed line in [language] (kept for the last few words), or null if not in the table */
    fun line(language: String, word: String): Line? {
        val key = "$language\u0000$word"
        synchronized(lines) { if (lines.containsKey(key)) return lines[key] }
        val t0 = TastaPerf.start()
        val value = table.getBytes(language, word)
        val parsed = value?.let { v ->
            var end = 0
            while (end < v.size && v[end] != ' '.code.toByte()) end++
            val count = String(v, 0, end, Charsets.US_ASCII).toLongOrNull() ?: return@let null
            Line(v, count)
        }
        TastaPerf.end("pairs-line", t0)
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
            ln(((leading(language, prev) ?: 0) + 0.5) / total)
        }
        val bestShare = prevShare.values.maxOrNull() ?: 0.0
        return languages.mapNotNull { language ->
            val total = total(language) ?: return@mapNotNull null
            val p = ((leading(language, w) ?: 0) + 0.5) / total
            val weight = if (cap <= 0.0) 0.0 else maxOf(-cap, (prevShare[language] ?: 0.0) - bestShare)
            val l = line(language, prev) ?: return@mapNotNull ln(p) + weight
            ln(((l.countOf(w) ?: 0) + SMOOTHING * p) / (l.count + SMOOTHING)) + weight
        }.maxOrNull()
    }

    /** the [languages] where [word] is over [TastaTune.sharedWordRatio] times rarer than in the one where it is most common */
    fun rareLanguages(languages: Collection<String>, word: String): Set<String> {
        if (TastaTune.sharedWordRatio <= 0 || !languages.all { isReady(it) }) return emptySet()
        val shares = languages.associateWith { count(it, word) / (total(it) ?: return emptySet()) }
        val most = shares.values.maxOrNull() ?: return emptySet()
        return shares.filterValues { it * TastaTune.sharedWordRatio < most }.keys
    }

    /** the one of [languages] where [word] is over [TastaTune.tieWordRatio] times more common than in any other, or null */
    fun clearLanguage(languages: Collection<String>, word: String): String? {
        if (TastaTune.tieWordRatio <= 0 || !languages.all { isReady(it) }) return null
        val shares = languages.distinct().map { it to count(it, word) / (total(it) ?: return null) }.sortedByDescending { it.second }
        val best = shares.firstOrNull()?.takeIf { it.second > 0 } ?: return null
        return if (shares.drop(1).all { it.second * TastaTune.tieWordRatio < best.second }) best.first else null
    }

    /** the language of [languages] where [word] is most common for its size, or null if none has it */
    fun mainLanguage(languages: Collection<String>, word: String): String? = languages
        .map { it to count(it, word).toDouble() / (total(it) ?: Double.MAX_VALUE) }
        .filter { it.second > 0 }.maxByOrNull { it.second }?.first

    /**
     * no less than [bestLogProbability] and [cachedLogProbability] of the same words, from the two words' own counts (a
     * pair is never seen more often than either of its words): rules a candidate out without reading its line of pairs
     */
    fun mostLogProbability(languages: Collection<String>, previous: String, word: String): Double? =
        languages.mapNotNull { language ->
            val total = total(language) ?: return@mapNotNull null
            val c = leading(language, word.lowercase()) ?: 0
            val prev = leading(language, previous.lowercase()) ?: 0
            ln((minOf(c, prev) + SMOOTHING * ((c + 0.5) / total)) / (prev + SMOOTHING))
        }.maxOrNull()

    /**
     * how well [word] fits after [previous] (null: after anything), for choosing between words that were swiped: no
     * worse than [SWITCH] below what it is after anything, as people switch languages in the middle of a sentence. A
     * word no table has (the user's own) counts as a rare one. Null if a table is not open.
     */
    fun fit(languages: Collection<String>, previous: String?, word: String): Double? {
        if (languages.isEmpty() || !languages.all { isReady(it) }) return null
        val alone = bestLogProbability(languages, null, word) ?: return null
        if (previous == null) return alone
        return maxOf(alone - SWITCH, bestLogProbability(languages, previous, word) ?: return null)
    }
    private const val SWITCH = 4.0

    /** the best of [logProbability] over [languages] (mixed typing: each pair in whichever language has it) */
    fun bestLogProbability(languages: Collection<String>, previous: String?, word: String): Double? =
        languages.mapNotNull { logProbability(it, previous, word) }.maxOrNull()
}
