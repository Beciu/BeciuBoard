// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.latin.tasta

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import helium314.keyboard.latin.utils.Log
import helium314.keyboard.latin.utils.prefs
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Two lists the user controls:
 * - excluded words are never suggested, never used as an autocorrection and never predicted
 *   (removed from the suggestion bar with long-press -> bin, or added in Settings);
 * - kept words are typed words that are never autocorrected: the user undid their autocorrection
 *   (backspace right after it, or the undo chip) [threshold] times. "tik" stays "tik", while the word
 *   it was corrected to ("țin") is still offered for everything else.
 * One undo already keeps the typed word for the rest of the session.
 */
object ExcludedWords {
    private const val TAG = "ExcludedWords"
    const val PREF_EXCLUDED = "tasta_excluded_words"
    /** until 1.0.2 undos were counted per corrected word, and enough of them excluded it */
    private const val PREF_UNDO_COUNTS_OLD = "tasta_undo_counts"
    const val PREF_UNDO_COUNTS = "tasta_typed_undo_counts"
    const val PREF_KEPT = "tasta_kept_words"
    const val PREF_LEARN_FROM_UNDO = "tasta_learn_from_undo"
    const val PREF_UNDO_THRESHOLD = "tasta_undo_threshold"
    const val DEFAULT_LEARN_FROM_UNDO = true
    const val DEFAULT_UNDO_THRESHOLD = 3

    const val REASON_UNDONE = "undone"
    const val REASON_REMOVED = "removed"
    const val REASON_MANUAL = "manual"

    @Serializable
    data class Entry(val reason: String, val count: Int = 0, val time: Long = System.currentTimeMillis(),
                     /** what the user typed and kept when undoing (e.g. "maine" for "mâine") */
                     val typed: String? = null)

    @Serializable
    data class Kept(val count: Int, /** the word autocorrect changed it to */ val correctedTo: String? = null,
                    val time: Long = System.currentTimeMillis())

    private val json = Json { ignoreUnknownKeys = true }
    private val excluded = ConcurrentHashMap<String, Entry>()
    private val kept = ConcurrentHashMap<String, Kept>()
    /** undone autocorrections per typed word */
    private val undoCounts = ConcurrentHashMap<String, Int>()
    /** typed words whose autocorrection was undone since the keyboard started: one undo is enough for now */
    private val keptThisSession = java.util.Collections.synchronizedSet(HashSet<String>())
    @Volatile private var loaded = false
    @Volatile private var prefs: SharedPreferences? = null
    private val listeners = mutableListOf<() -> Unit>()

    private fun key(word: String) = word.trim().lowercase(Locale.ROOT)

    @Synchronized
    fun init(context: Context) {
        if (loaded) return
        val p = context.prefs()
        prefs = p
        runCatching {
            p.getString(PREF_EXCLUDED, null)?.let { excluded.putAll(json.decodeFromString<Map<String, Entry>>(it)) }
            p.getString(PREF_KEPT, null)?.let { kept.putAll(json.decodeFromString<Map<String, Kept>>(it)) }
            p.getString(PREF_UNDO_COUNTS, null)?.let { undoCounts.putAll(json.decodeFromString<Map<String, Int>>(it)) }
        }.onFailure { Log.e(TAG, "could not read excluded words", it) }
        loaded = true
        migrate(p)
        runCatching { britishWords = context.assets.open("keep/en.txt").bufferedReader().useLines { it.toHashSet() } }
            .onFailure { Log.e(TAG, "could not read the British words", it) }
        runCatching { TastaTwoSlips.setHyphenated(context.assets.open("keep/ro-hyphen.txt").bufferedReader().readLines()) }
            .onFailure { Log.e(TAG, "could not read the words with a hyphen", it) }
    }

    /** 1.0.2 excluded the corrected word after 3 undos; now the typed word is kept instead */
    private fun migrate(p: SharedPreferences) {
        val old = excluded.filterValues { it.reason == REASON_UNDONE }
        if (old.isEmpty() && !p.contains(PREF_UNDO_COUNTS_OLD)) return
        old.forEach { (word, entry) ->
            excluded.remove(word)
            entry.typed?.takeIf { it.isNotEmpty() }?.let { kept.putIfAbsent(it, Kept(entry.count, word, entry.time)) }
        }
        p.edit { remove(PREF_UNDO_COUNTS_OLD) } // counted per corrected word: the typed word is unknown
        save()
        Log.i(TAG, "moved ${old.size} undone words to the kept list")
    }

    /** fast check used for every suggestion; [typedWord] is never filtered out */
    @JvmStatic
    fun isExcluded(word: String, typedWord: CharSequence?): Boolean {
        if (excluded.isEmpty()) return false
        val k = key(word)
        if (!excluded.containsKey(k)) return false
        return typedWord == null || key(typedWord.toString()) != k
    }

    @JvmStatic
    fun isExcluded(word: String): Boolean = excluded.containsKey(key(word))

    /** true if the user undid the autocorrection of this typed word: it is not autocorrected */
    @JvmStatic
    fun isKeptAsTyped(word: String): Boolean {
        val k = key(word)
        return keptThisSession.contains(k) || kept.containsKey(k) || (TastaTune.keepTextingWords && k in TEXTING_WORDS)
                || (TastaTune.keepBritishWords && k in britishWords)
    }

    /** words the American dictionary lacks, mostly British spellings (colour, tyre, cheque): right as they are, not typos of
     *  the American ones (color, type, chewie). Built from the British dictionary by out/loop-scripts/british.py */
    @Volatile private var britishWords: Set<String> = emptySet()

    /** what a chat abbreviation stands for, or null if it is none, has other meanings (ig, fr) or the user keeps it as typed */
    fun textingMeaning(word: String): List<String>? {
        val k = key(word)
        if (keptThisSession.contains(k) || kept.containsKey(k)) return null
        return TEXTING_MEANINGS[k]
    }

    private val TEXTING_MEANINGS = mapOf(
        "pls" to listOf("please"), "plz" to listOf("please"), "thx" to listOf("thanks"), "ty" to listOf("thanks"),
        "btw" to listOf("anyway"), "tho" to listOf("though"), "ppl" to listOf("people"), "bc" to listOf("because"),
        "cuz" to listOf("because"), "ur" to listOf("your", "you're"), "rn" to listOf("now"), "smth" to listOf("something"),
        "sth" to listOf("something"), "tf" to listOf("hell"), "tmrw" to listOf("tomorrow"), "tmr" to listOf("tomorrow"),
        "rly" to listOf("really"), "sry" to listOf("sorry"), "dm" to listOf("message"), "np" to listOf("problem"),
        "ofc" to listOf("course"), "gn" to listOf("night"), "ms" to listOf("mersi", "mulțumesc"),
        "mrs" to listOf("mersi", "mulțumesc"), "pt" to listOf("pentru"), "tb" to listOf("trebuie"),
        "tre" to listOf("trebuie"), "cf" to listOf("faci"), "nmk" to listOf("nimic"), "nmc" to listOf("nimic"),
        "bn" to listOf("bine"), "sal" to listOf("salut"), "frt" to listOf("frate", "foarte"), "nush" to listOf("știu"),
        "cv" to listOf("ceva"), "dp" to listOf("după"), "vb" to listOf("vorbim", "vorba", "vorbă"), "dk" to listOf("dacă"),
        "bv" to listOf("bravo"), "cnv" to listOf("cineva"), "msj" to listOf("mesaj"), "mna" to listOf("mama"),
        "plm" to listOf("naiba"), "drq" to listOf("dracu", "naiba"), "pp" to listOf("pupici"), "dc" to listOf("ce"),
    )

    /** common chat abbreviations, English and Romanian: typed on purpose, never "corrected" (pls -> plus, tbh -> both) */
    private val TEXTING_WORDS = setOf(
        "pls", "plz", "thx", "thnx", "ty", "tysm", "idk", "idc", "lol", "lmao", "lmfao", "omg", "btw", "brb", "tbh",
        "imo", "imho", "lmk", "rn", "tho", "ppl", "bc", "cuz", "ur", "np", "nvm", "smh", "fyi", "asap", "irl", "ikr",
        "wyd", "hbu", "wbu", "ofc", "gg", "gn", "jk", "ily", "ttyl", "afaik",
        "smth", "sth", "stfu", "sybau", "ffs", "wtf", "wth", "ngl", "fr", "frfr", "istg", "tf", "smth", "af", "bruh", "ong",
        "wp", "afk", "dm", "dms", "pov", "fomo", "goat", "imo", "lmk", "tmrw", "tmr", "rly", "sry", "srsly", "ofc", "ig",
        // Romanian: mersi, pentru, de ce, trebuie, ce faci, nimic, bine, salut, pupici, frate
        "ms", "mrs", "pt", "dc", "tb", "cf", "nmk", "bn", "sal", "pp", "pwp", "frt",
        // Romanian slang: dracu, pula mea, nu știu, ceva, după, vorbim, dacă, nimic, bravo, cineva, tre(buie), mama
        "drq", "plm", "pzd", "nush", "nuș", "cv", "dp", "vb", "vb", "dk", "nmc", "bv", "cnv", "tre", "msj", "nb", "mna", "bnn")

    fun all(): Map<String, Entry> = excluded.toSortedMap()

    fun kept(): Map<String, Kept> = kept.toSortedMap()

    /** typed words whose autocorrection was undone, but not often enough to keep them for good */
    fun pending(): Map<String, Int> = undoCounts.filterKeys { !kept.containsKey(it) }.toSortedMap()

    fun threshold(context: Context): Int =
        context.prefs().getInt(PREF_UNDO_THRESHOLD, DEFAULT_UNDO_THRESHOLD).coerceIn(1, 20)

    /**
     * An autocorrection from [typedWord] to [committedWord] was undone.
     * Returns true if this put [typedWord] on the kept list (it is never autocorrected again).
     */
    @JvmStatic
    fun recordUndo(context: Context, committedWord: String, typedWord: CharSequence): Boolean {
        init(context)
        lastUndo = null
        val p = context.prefs()
        if (!p.getBoolean(PREF_LEARN_FROM_UNDO, DEFAULT_LEARN_FROM_UNDO)) return false
        val t = key(typedWord.toString())
        // a pure capitalization change is not a rejection of the correction
        if (t.isEmpty() || t == key(committedWord)) return false
        lastUndo = Undo(t, keptThisSession.contains(t), undoCounts[t], kept.containsKey(t))
        keptThisSession.add(t)
        if (kept.containsKey(t)) return false
        val count = (undoCounts[t] ?: 0) + 1
        undoCounts[t] = count
        val nowKept = count >= threshold(context)
        if (nowKept) {
            kept[t] = Kept(count, key(committedWord))
            undoCounts.remove(t)
        }
        save()
        Log.i(TAG, "undo of '$committedWord' (typed '$typedWord'): $count, kept: $nowKept")
        return nowKept
    }

    /** what was known about [word] before its last undo */
    private class Undo(val word: String, val keptThisSession: Boolean, val count: Int?, val kept: Boolean)
    private var lastUndo: Undo? = null

    /**
     * The last undo was none: the user went on deleting (vina -> vină, deleted to write something else), or made another
     * word of it. Everything is again as it was before.
     */
    @JvmStatic
    fun withdrawUndo(context: Context) {
        val undo = lastUndo ?: return
        lastUndo = null
        if (!undo.keptThisSession) keptThisSession.remove(undo.word)
        if (undo.kept) return // it was on the list before, nothing was counted
        kept.remove(undo.word)
        if (undo.count == null) undoCounts.remove(undo.word) else undoCounts[undo.word] = undo.count
        save()
        Log.i(TAG, "undo of '${undo.word}' withdrawn")
    }

    /** never autocorrect the typed [word] (from the pending list in Settings) */
    fun keep(context: Context, word: String) {
        init(context)
        val k = key(word)
        if (k.isEmpty()) return
        kept[k] = Kept(undoCounts.remove(k) ?: 0)
        save()
    }

    /** autocorrect the typed [word] again */
    fun unkeep(context: Context, word: String) {
        init(context)
        val k = key(word)
        kept.remove(k)
        undoCounts.remove(k)
        keptThisSession.remove(k)
        save()
    }

    fun add(context: Context, word: String, reason: String) {
        init(context)
        val k = key(word)
        if (k.isEmpty()) return
        excluded[k] = Entry(reason)
        save()
    }

    /** removed from the suggestion bar by the user (long-press -> bin) */
    @JvmStatic
    fun addRemoved(word: String) {
        val k = key(word)
        if (k.isEmpty() || prefs == null) return
        excluded[k] = Entry(REASON_REMOVED)
        save()
    }

    fun remove(context: Context, word: String) {
        init(context)
        val k = key(word)
        excluded.remove(k)
        save()
    }

    fun forgetPending(context: Context, word: String) {
        init(context)
        undoCounts.remove(key(word))
        save()
    }

    fun addListener(l: () -> Unit) = synchronized(listeners) { listeners.add(l) }
    fun removeListener(l: () -> Unit) = synchronized(listeners) { listeners.remove(l) }

    private fun save() {
        val p = prefs ?: return
        p.edit {
            putString(PREF_EXCLUDED, json.encodeToString(HashMap(excluded)))
            putString(PREF_KEPT, json.encodeToString(HashMap(kept)))
            putString(PREF_UNDO_COUNTS, json.encodeToString(HashMap(undoCounts)))
        }
        synchronized(listeners) { listeners.toList() }.forEach { runCatching { it() } }
    }

    /** prefs were replaced, e.g. by restoring a backup */
    @Synchronized
    fun reload(context: Context) {
        loaded = false
        excluded.clear()
        kept.clear()
        undoCounts.clear()
        init(context)
    }
}
