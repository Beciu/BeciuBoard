// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.latin.tasta

import android.content.Context

/**
 * Tasta: words typed with their letters in the wrong order (aswmoe -> awesome, foaert -> foarte). The table
 * (assets/anagrams/<language>.txt, built by out/loop-scripts/build_anagrams.py from the subtitle word counts) maps
 * "first letter + the other letters sorted" to the most common word with those letters: "count word second", where
 * second is the count of the next most common one. See [TastaMappedTable].
 */
object TastaAnagrams {
    private val table = TastaMappedTable("anagrams")
    @Volatile private var appContext: Context? = null

    @JvmStatic
    fun init(context: Context) {
        appContext = context.applicationContext
    }

    /** start opening [language]'s table in the background, if not done */
    fun prepare(language: String) {
        appContext?.let { table.prepare(it, language) }
    }

    /** first letter + the other letters sorted, lowercase without diacritics; null for short or non-letter words */
    fun key(word: String): String? {
        val s = TastaText.strip(word.lowercase())
        if (s.length < 4 || !s.all { it in 'a'..'z' }) return null
        return s[0] + s.substring(1).toCharArray().sorted().joinToString("")
    }

    class Entry(val word: String, val count: Long, val second: Long)

    /** the most common word with the letters of [word] over [languages], with the next best count, or null */
    fun lookup(languages: Collection<String>, word: String): Entry? {
        val k = key(word) ?: return null
        var best: Entry? = null
        for (language in languages) {
            val v = table.get(language, k)?.split(' ') ?: continue
            if (v.size < 3) continue
            val e = Entry(v[1], v[0].toLongOrNull() ?: continue, v[2].toLongOrNull() ?: 0)
            val b = best
            best = when {
                b == null -> e
                e.count > b.count -> Entry(e.word, e.count, maxOf(e.second, if (e.word == b.word) b.second else b.count))
                else -> Entry(b.word, b.count, maxOf(b.second, if (e.word == b.word) e.second else e.count))
            }
        }
        return best
    }
}
