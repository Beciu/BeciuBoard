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

    /** Romanian words with a hyphen (s-a, n-am, spune-mi) and their bare letters, by the number of letters */
    @Volatile private var hyphenated: Map<Int, List<Pair<String, String>>> = emptyMap()
    fun setHyphenated(words: List<String>) {
        hyphenated = words.filter { '-' in it }.map { it to TastaText.strip(it).replace("-", "") }.groupBy { it.second.length }
    }

    /** the words with a hyphen that have the letters of [typed] (true) or are one slip away from it (false) */
    fun hyphenated(typed: String): List<Pair<String, Boolean>> {
        val t = TastaText.strip(typed)
        val out = ArrayList<Pair<String, Boolean>>()
        for (n in t.length - 1..t.length + 1) for ((word, letters) in hyphenated[n] ?: continue)
            if (letters == t) out.add(word to true) else if (isOneSlip(t, letters)) out.add(word to false)
        return out
    }

    /** whether the letters of [word] are one slip from those of [typed] */
    fun isOneSlipFrom(typed: String, word: String) = isOneSlip(TastaText.strip(typed), TastaText.strip(word).replace("-", ""))

    /** [t] is [w] with a neighbouring key, two letters swapped, a letter left out (not the first) or one doubled */
    private fun isOneSlip(t: String, w: String): Boolean {
        var i = 0
        while (i < t.length && i < w.length && t[i] == w[i]) i++
        return when (t.length - w.length) {
            0 -> i < w.length && (near(t[i], w[i]) && t.regionMatches(i + 1, w, i + 1, w.length - i - 1)
                || i + 1 < w.length && t[i] == w[i + 1] && t[i + 1] == w[i] && t.regionMatches(i + 2, w, i + 2, w.length - i - 2))
            -1 -> i > 0 && t.regionMatches(i, w, i + 1, t.length - i)
            1 -> i > 0 && t[i] == t[i - 1] && t.regionMatches(i + 1, w, i, w.length - i)
            else -> false
        }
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

    // the rules after a space ask for the same word's list several times
    private val oneSlips = object : LinkedHashMap<Pair<String, List<String>>, List<String>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Pair<String, List<String>>, List<String>>?) = size > 8
    }
    private val executor = java.util.concurrent.Executors.newSingleThreadExecutor()

    /** look up [oneSlip] of a word just typed in the background: the rules ask for it when the next word is done */
    fun prepareOneSlip(typed: String, languages: Collection<String>) {
        if (typed.length < 2 || typed.length > 24) return
        val asked = languages.toList()
        executor.execute { oneSlip(typed, asked) }
    }

    /** the dictionary words of [languages] one slip from [typed] (diacritics ignored), most common form of each */
    fun oneSlip(typed: String, languages: Collection<String>): List<String> {
        val asked = typed to languages.toList()
        synchronized(oneSlips) { oneSlips[asked]?.let { return it } }
        // not kept while a word index is still loading
        val complete = languages.all { TastaCompletions.isReady(it) }
        val words = findOneSlip(typed, languages)
        if (complete) synchronized(oneSlips) { oneSlips[asked] = words }
        return words
    }

    private fun findOneSlip(typed: String, languages: Collection<String>): List<String> {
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

    private val twoSlips = object : LinkedHashMap<Pair<String, List<String>>, List<Candidate>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Pair<String, List<String>>, List<Candidate>>?) = size > 8
    }

    /** look up [candidates] of a typo just corrected in the background, for the rules that run when the next word is done */
    fun prepareCandidates(typed: String, languages: Collection<String>) {
        if (typed.length < 3 || typed.length > 24) return
        val asked = languages.toList()
        executor.execute { candidates(typed, asked) }
    }

    /** words of [languages] up to two slips from [typed], the fewest slips first, then the most common */
    fun candidates(typed: String, languages: Collection<String>): List<Candidate> {
        val asked = typed to languages.toList()
        synchronized(twoSlips) { twoSlips[asked]?.let { return it } }
        val complete = languages.all { TastaCompletions.isReady(it) }
        val words = findCandidates(typed, languages)
        if (complete) synchronized(twoSlips) { twoSlips[asked] = words }
        return words
    }

    private fun findCandidates(typed: String, languages: Collection<String>): List<Candidate> {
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
