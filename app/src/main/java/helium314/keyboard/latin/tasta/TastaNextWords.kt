// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.latin.tasta

import android.content.Context

/**
 * Tasta: the next word after the last TWO words (a word pair only looks at the last one).
 *
 * The table (assets/nextwords/<language>.txt, built from subtitles by out/loop-scripts/tri_merge.py) holds, for two-word
 * contexts seen often enough, the 3 most likely next words where they differ from what the last word alone predicts:
 * "w1 w2<TAB>t1 s1 t2 s2 t3 s3", scores x 1000. See [TastaMappedTable].
 */
object TastaNextWords {
    private val table = TastaMappedTable("nextwords")
    @Volatile private var appContext: Context? = null

    @JvmStatic
    fun init(context: Context) {
        appContext = context.applicationContext
    }

    /** start opening [language]'s table in the background, if not done */
    @JvmStatic
    fun prepare(language: String) {
        appContext?.let { table.prepare(it, language) }
    }

    /** the next words after [first] [second] in [language] with scores (0-1000), most likely first; empty if not known */
    @JvmStatic
    fun lookup(language: String, first: String, second: String): List<Pair<String, Int>> {
        val parts = table.get(language, "${first.lowercase()} ${second.lowercase()}")?.split(' ') ?: return emptyList()
        return (0 until parts.size / 2).mapNotNull { i -> parts[2 * i + 1].toIntOrNull()?.let { parts[2 * i] to it } }
    }
}
