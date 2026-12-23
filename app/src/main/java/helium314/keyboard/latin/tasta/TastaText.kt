// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.latin.tasta

import java.text.Normalizer
import java.util.Locale

object TastaText {
    private val combiningMarks = Regex("\\p{Mn}+")

    /** lowercase, without diacritics; also maps cedilla ş/ţ and comma ș/ț to s/t */
    @JvmStatic
    fun strip(word: String): String {
        // most words are plain a-z: skip the Unicode normalization and the regex (called for every candidate on every key)
        if (word.all { it.code < 0x80 }) return word.lowercase(Locale.ROOT)
        return combiningMarks.replace(Normalizer.normalize(word.lowercase(Locale.ROOT), Normalizer.Form.NFD), "")
    }

    /** true if [suggestion] is [typed] with diacritics or hyphens added or changed (sa -> să, si -> și,
     *  nam -> n-am, tiam -> ți-am, intro -> într-o), case ignored */
    @JvmStatic
    fun isDiacriticVariant(typed: String, suggestion: String): Boolean {
        val t = typed.lowercase(Locale.ROOT)
        val s = suggestion.lowercase(Locale.ROOT)
        // a hyphen may be added (sa -> s-a), but one the user typed is kept (Te-am never becomes Team)
        if (t.count { it == '-' } > s.count { it == '-' }) return false
        return t != s && strip(t).replace("-", "") == strip(s).replace("-", "")
    }

    /** true if [suggestion] only adds hyphens (and maybe diacritics) to [typed]: nam -> n-am, sia -> și-a */
    @JvmStatic
    fun addsHyphen(typed: String, suggestion: String): Boolean =
        '-' in suggestion && '-' !in typed && isDiacriticVariant(typed, suggestion)

    /** true if the two words differ only in a final a / ă (Romanian: casa = the house, casă = a house) */
    @JvmStatic
    fun differsOnlyInFinalA(a: String, b: String): Boolean {
        val x = a.lowercase(Locale.ROOT)
        val y = b.lowercase(Locale.ROOT)
        if (x.length != y.length || x.length < 3 || x.dropLast(1) != y.dropLast(1)) return false // sa / să: frequency decides
        return setOf(x.last(), y.last()) == setOf('a', 'ă')
    }

    /** true if [suggestion] is the same word as [typed], spelled with other case, diacritics or apostrophes
     *  (i -> I, ill -> I'll, sa -> să), so replacing it does not change which word the user meant */
    @JvmStatic
    fun isSpellingVariant(typed: String, suggestion: String): Boolean {
        fun letters(w: String) = strip(w).replace("'", "").replace("\u2019", "").replace("-", "")
        return typed != suggestion && letters(typed) == letters(suggestion)
    }

    /**
     * Typing distance between [typed] and [word], without diacritics and case: one letter missing, extra, wrong
     * or two letters swapped count 1; a letter typed twice by a double tap (kkonw, teleffonl) counts 0.
     */
    @JvmStatic
    fun nearMissDistance(typed: String, word: String): Int {
        val a = strip(typed)
        val b = strip(word)
        val d = Array(a.length + 1) { IntArray(b.length + 1) }
        fun doubled(i: Int) = i > 1 && a[i - 1] == a[i - 2]
        for (i in 1..a.length) d[i][0] = d[i - 1][0] + if (doubled(i)) 0 else 1
        for (j in 1..b.length) d[0][j] = j
        for (i in 1..a.length) for (j in 1..b.length) {
            var v = minOf(d[i - 1][j] + (if (doubled(i)) 0 else 1), d[i][j - 1] + 1,
                d[i - 1][j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1)
            if (i > 1 && j > 1 && a[i - 1] == b[j - 2] && a[i - 2] == b[j - 1]) v = minOf(v, d[i - 2][j - 2] + 1)
            d[i][j] = v
        }
        return d[a.length][b.length]
    }

    /** English words always written with a capital that are not names: days, months, languages, nationalities */
    val ENGLISH_CAPITALS = listOf(
        "Monday", "Tuesday", "Wednesday", "Thursday", "Friday", "Saturday", "Sunday",
        "January", "February", "March", "April", "June", "July", "August", "September", "October", "November", "December",
        "English", "British", "American", "French", "German", "Spanish", "Italian", "Romanian", "Russian", "Chinese",
        "Japanese", "Korean", "Portuguese", "Dutch", "Greek", "Turkish", "Polish", "Hungarian", "Swedish", "Irish",
        "Scottish", "Canadian", "Australian", "Indian", "Arabic", "European", "African", "Asian", "Mexican", "Brazilian",
        "Christmas", "Easter"
    )
}
