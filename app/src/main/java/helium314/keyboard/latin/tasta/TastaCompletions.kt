// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.latin.tasta

import android.content.Context
import helium314.keyboard.latin.tasta.glide.TastaGlide
import helium314.keyboard.latin.utils.Log
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * Tasta: words that start with what was typed, from the whole dictionary.
 *
 * The decoder only returns its best 18 candidates for the letters typed so far, mostly corrections, so a common
 * word that starts with them is often not among them (pl: plajă, plăcere). This keeps the most frequent words of
 * each language (the list glide typing uses), sorted by their letters without diacritics, and answers
 * "the most common words starting with these letters" with a binary search.
 */
object TastaCompletions {
    private const val TAG = "TastaCompletions"
    private const val MIN_FREQUENCY = 80

    /** words sorted by [keys], their letters without diacritics */
    private class Index(val words: Array<String>, val freqs: IntArray, val keys: Array<String>) {
        // which hashes occur (256 KB): the typo rules look up hundreds of made-up spellings after a space, nearly all
        // of them no words, and this answers "surely not" without the binary search
        private val seen = LongArray(1 shl 15)
        init { for (k in keys) slot(k).let { seen[it ushr 6] = seen[it ushr 6] or (1L shl (it and 63)) } }
        private fun slot(key: String): Int { val h = key.hashCode() * -0x61c88647; return (h ushr 11) }
        fun mayHave(key: String): Boolean = slot(key).let { seen[it ushr 6] and (1L shl (it and 63)) != 0L }
    }

    private val indexes = ConcurrentHashMap<String, Index>()
    private val loading = ConcurrentHashMap.newKeySet<String>()
    private val executor = Executors.newSingleThreadExecutor()
    @Volatile private var appContext: Context? = null

    @JvmStatic
    fun init(context: Context) {
        appContext = context.applicationContext
    }

    /** start loading [locale]'s words in the background, if not done */
    @JvmStatic
    fun prepare(locale: Locale) {
        val context = appContext ?: return
        val language = locale.language
        if (indexes.containsKey(language) || !loading.add(language)) return
        executor.execute {
            try {
                val start = System.currentTimeMillis()
                val list = TastaGlide.loadWords(context, locale) ?: return@execute
                // rarer words are never shown as completions (completionMinFrequency), so they need no RAM here
                val keep = list.words.indices.filter { !list.offensive[it] && list.freqs[it] >= MIN_FREQUENCY }
                    .map { TastaText.strip(list.words[it]) to it }.sortedBy { it.first }
                indexes[language] = Index(Array(keep.size) { list.words[keep[it].second] }, IntArray(keep.size) { list.freqs[keep[it].second] },
                    Array(keep.size) { keep[it].first })
                Log.i(TAG, "completions for $language: ${keep.size} words in ${System.currentTimeMillis() - start} ms")
            } catch (e: Throwable) {
                Log.w(TAG, "could not load completions for $language", e)
            } finally {
                loading.remove(language)
            }
        }
    }

    fun isReady(language: String) = indexes.containsKey(language)

    /** the most common word of [language] whose letters without diacritics are exactly [key] (lowercase), or null */
    @JvmStatic
    fun exact(language: String, key: String): Pair<String, Int>? {
        val index = indexes[language] ?: return null
        if (!index.mayHave(key)) return null
        var lo = 0
        var hi = index.keys.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (index.keys[mid] < key) lo = mid + 1 else hi = mid
        }
        var best = -1
        while (lo < index.keys.size && index.keys[lo] == key) {
            if (best < 0 || index.freqs[lo] > index.freqs[best]) best = lo
            lo++
        }
        return if (best < 0) null else index.words[best] to index.freqs[best]
    }

    /** recent answers of [complete]: a short prefix matches thousands of words, and the same prefixes come back all the time */
    private val recent = object : LinkedHashMap<String, List<Pair<String, Int>>>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<Pair<String, Int>>>?) = size > 512
    }

    /** up to [limit] (word, frequency) of [language] starting with [prefix] (letters compared without diacritics), most common first */
    @JvmStatic
    fun complete(language: String, prefix: String, limit: Int): List<Pair<String, Int>> {
        val index = indexes[language] ?: return emptyList()
        val key = TastaText.strip(prefix)
        if (key.isEmpty()) return emptyList()
        val cacheKey = "$language\u0000$limit\u0000$key"
        synchronized(recent) { recent[cacheKey] }?.let { return it }
        val result = scan(index, key, limit)
        synchronized(recent) { recent[cacheKey] = result }
        return result
    }

    private fun scan(index: Index, key: String, limit: Int): List<Pair<String, Int>> {
        var lo = 0
        var hi = index.keys.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (index.keys[mid] < key) lo = mid + 1 else hi = mid
        }
        val best = ArrayList<Int>(limit + 1)
        var i = lo
        while (i < index.keys.size && index.keys[i].startsWith(key)) {
            val w = i
            val f = index.freqs[w]
            if (best.size < limit || f > index.freqs[best.last()]) {
                var pos = best.size
                while (pos > 0 && index.freqs[best[pos - 1]] < f) pos--
                best.add(pos, w)
                if (best.size > limit) best.removeAt(best.size - 1)
            }
            i++
        }
        return best.map { index.words[it] to index.freqs[it] }
    }
}
