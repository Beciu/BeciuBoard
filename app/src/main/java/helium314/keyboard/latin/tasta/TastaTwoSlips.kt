// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.latin.tasta

/**
 * Tasta: dictionary words up to two slips away from an unknown typed word, for words the decoder can't fix
 * (hsould -> should, osrrry -> sorry, pllceat -> plecat, urrmtorul -> următorul).
 *
 * A slip is a letter too many (free when it repeats the one before: a key tapped twice), two letters swapped,
 * a neighbouring key, or a letter left out. A second slip is only looked for after a swap or a doubled letter,
 * which keeps it to a few thousand lookups in the [TastaCompletions] index.
 */
object TastaTwoSlips {
    class Candidate(val word: String, val frequency: Int, val slips: Int)

    private val ROWS = arrayOf("qwertyuiop", "asdfghjkl", "zxcvbnm")
    private val row = IntArray(128) { -1 }
    private val col = FloatArray(128)
    init {
        for ((r, keys) in ROWS.withIndex()) for ((i, c) in keys.withIndex()) { row[c.code] = r; col[c.code] = i + 0.5f * r }
    }
    private fun near(a: Char, b: Char): Boolean {
        if (a.code >= 128 || b.code >= 128 || row[a.code] < 0 || row[b.code] < 0) return false
        return kotlin.math.abs(row[a.code] - row[b.code]) <= 1 && kotlin.math.abs(col[a.code] - col[b.code]) <= 1.1f
    }

    /** one slip from [k]: variant -> cost (0 for a doubled letter); [structural] gets the swaps and doubled letters */
    private fun edits(k: String, structural: MutableSet<String>?): Map<String, Int> {
        val out = HashMap<String, Int>()
        for (i in k.indices) {
            val x = k.removeRange(i, i + 1)
            if (i > 0 && k[i] == k[i - 1]) { out[x] = 0; structural?.add(x) } else out.putIfAbsent(x, 1)
        }
        for (i in 0 until k.length - 1) {
            val x = k.substring(0, i) + k[i + 1] + k[i] + k.substring(i + 2)
            out.putIfAbsent(x, 1); structural?.add(x)
        }
        for (i in k.indices) for (c in 'a'..'z')
            if (c != k[i] && near(c, k[i])) out.putIfAbsent(k.substring(0, i) + c + k.substring(i + 1), 1)
        for (i in 0..k.length) for (c in 'a'..'z') out.putIfAbsent(k.substring(0, i) + c + k.substring(i), 1)
        return out
    }

    /** the dictionary words of [languages] one slip from [typed] (diacritics ignored), most common form of each */
    fun oneSlip(typed: String, languages: Collection<String>): List<String> {
        val key = TastaText.strip(typed)
        if (key.isEmpty() || key.any { it !in 'a'..'z' }) return emptyList()
        val found = LinkedHashMap<String, Pair<String, Int>>()
        for (x in edits(key, null).keys) {
            if (x == key || x.isEmpty()) continue
            for (language in languages) {
                val (w, f) = TastaCompletions.exact(language, x) ?: continue
                val old = found[x]
                if (old == null || f > old.second) found[x] = w to f
            }
        }
        return found.values.map { it.first }
    }

    /** words of [languages] up to two slips from [typed], the fewest slips first, then the most common */
    fun candidates(typed: String, languages: Collection<String>): List<Candidate> {
        val key = TastaText.strip(typed)
        if (key.length < 3 || key.any { it !in 'a'..'z' }) return emptyList()
        val found = HashMap<String, Candidate>()
        fun look(x: String, cost: Int) {
            if (x == key || x.isEmpty()) return
            for (language in languages) {
                val (w, f) = TastaCompletions.exact(language, x) ?: continue
                val old = found[x]
                if (old == null || cost < old.slips || cost == old.slips && f > old.frequency) found[x] = Candidate(w, f, cost)
            }
        }
        val structural = HashSet<String>()
        val first = edits(key, structural)
        for ((x, c) in first) look(x, c)
        for (x in structural) {
            if (x.length < 3) continue
            val c = first[x] ?: continue
            for ((y, c2) in edits(x, null)) if (c + c2 <= 2) look(y, c + c2)
        }
        return found.values.sortedWith(compareBy<Candidate> { it.slips }.thenByDescending { it.frequency })
    }
}
