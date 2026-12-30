// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.latin.tasta.glide

import android.content.Context
import com.android.inputmethod.latin.BinaryDictionary
import helium314.keyboard.keyboard.Keyboard
import helium314.keyboard.latin.DictionaryFacilitator
import helium314.keyboard.latin.NgramContext
import helium314.keyboard.latin.common.InputPointers
import helium314.keyboard.latin.dictionary.Dictionary
import helium314.keyboard.latin.dictionary.DictionaryFactory
import helium314.keyboard.latin.dictionary.DictionaryInfoUtils
import helium314.keyboard.latin.settings.Settings
import helium314.keyboard.latin.suggestions.SuggestedWordInfo
import helium314.keyboard.latin.suggestions.SuggestionResults
import helium314.keyboard.latin.tasta.ExcludedWords
import helium314.keyboard.latin.tasta.TastaPairs
import helium314.keyboard.latin.tasta.TastaText
import helium314.keyboard.latin.tasta.TastaTouch
import helium314.keyboard.latin.tasta.TastaTune
import helium314.keyboard.latin.utils.Log
import java.io.File
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Tasta: open-source glide (gesture) typing, used when the closed Google library is not there.
 *
 * Shape + location matching in the spirit of SHARK2: the swipe is resampled to [N] points and
 * compared with the ideal path through the key centres of each candidate word. Candidates are
 * found quickly: the first and last letters must be near the start and end of the swipe, and
 * every letter's key must be near the swipe somewhere. Word frequency and next-word context
 * from the main dictionary decide between paths that look alike.
 *
 * All languages of the keyboard are decoded together (the main one and the ones added for multilingual typing), each
 * with its own word list. Letters without a key are swiped over the key they belong to (ș: s, ł: l, ß: s).
 */
object TastaGlide {
    private const val TAG = "TastaGlide"
    private const val N = 48
    private const val MAX_WORDS = 160_000
    private const val MAX_CANDIDATES = 30_000
    private const val RESULTS = 18
    private const val CONTEXT_BONUS = 2.0f

    /** offset from touch coordinates to keyboard coordinates, set by MainKeyboardView */
    @JvmField @Volatile var correctionX = 0
    @JvmField @Volatile var correctionY = 0

    private val executor = Executors.newSingleThreadScheduledExecutor()
    @Volatile private var appContext: Context? = null
    /** the word lists of the languages in use */
    private val lists = ConcurrentHashMap<Locale, WordList>()
    private val loading: MutableSet<Locale> = ConcurrentHashMap.newKeySet()
    /** languages without a dictionary: looked for again when the keyboard opens the next time */
    private val missing: MutableSet<Locale> = ConcurrentHashMap.newKeySet()
    @Volatile private var wanted: Set<Locale> = emptySet()
    /** the letter keys of the last keyboard, with the words of each list on them */
    private var keys: KeyMap? = null
    private val indexes = HashMap<Locale, WordIndex>()
    private var personalIndex: WordIndex? = null

    internal class WordList(val locale: Locale, val words: Array<String>, val freqs: IntArray, val offensive: BooleanArray)

    /** start loading the word lists for [locales] in the background, if needed; lists of other languages are dropped */
    @JvmStatic
    fun prepare(context: Context, locales: Collection<Locale>) {
        missing.clear()
        load(context, locales)
    }

    private fun load(context: Context, locales: Collection<Locale>) {
        val app = context.applicationContext
        appContext = app
        wanted = locales.toSet()
        lists.keys.retainAll(wanted)
        for (locale in wanted) {
            if (lists.containsKey(locale) || locale in missing || !loading.add(locale)) continue
            executor.execute {
                val start = System.currentTimeMillis()
                val list = runCatching { loadWords(app, locale) }
                    .onFailure { Log.w(TAG, "could not load glide words for $locale", it) }.getOrNull()
                if (list == null) missing.add(locale)
                else if (locale in wanted) {
                    lists[locale] = list
                    Log.i(TAG, "glide words for $locale: ${list.words.size} in ${System.currentTimeMillis() - start} ms")
                }
                loading.remove(locale)
            }
        }
    }

    /** the user's own words (saved, contacts, typed several times), in memory only */
    @Volatile private var personal: WordList? = null
    @Volatile private var personalReadAt = 0L

    /** read the user's own words again, in the background */
    @JvmStatic
    fun preparePersonal(facilitator: DictionaryFacilitator) {
        val now = android.os.SystemClock.elapsedRealtime()
        if (!TastaTune.glidePersonal || personalReadAt != 0L && now - personalReadAt < PERSONAL_REFRESH_MS) return
        personalReadAt = now
        executor.execute { readPersonal(facilitator) }
        // a dictionary that changed (a word saved just now) only starts loading when it is read: look once more
        executor.schedule({ readPersonal(facilitator) }, PERSONAL_SECOND_LOOK_MS, TimeUnit.MILLISECONDS)
    }

    private fun readPersonal(facilitator: DictionaryFacilitator) {
        val start = System.nanoTime()
        val byType = runCatching { facilitator.personalWords }.onFailure { Log.w(TAG, "could not read personal words", it) }.getOrNull()
        if (byType == null) { personalReadAt = 0L; return } // busy: try again the next time
        if (helium314.keyboard.latin.BuildConfig.DEBUG)
            Log.d(TAG, "personal: " + byType.map { (t, w) -> t + " " + w.size + " " + w.entries.take(40) })
        val found = LinkedHashMap<String, Int>()
        for ((type, words) in byType) for ((word, probability) in words) {
            if (word.length < 2 || !word.all { isWordChar(it) }) continue
            val frequency = when (type) {
                Dictionary.TYPE_USER -> SAVED_FREQUENCY
                Dictionary.TYPE_CONTACTS -> CONTACT_FREQUENCY
                // typed once is not enough, it may be a typo
                else -> if (probability < TastaTune.glideTypedProbability) continue else TYPED_FREQUENCY
            }
            found.merge(word, frequency) { a, b -> max(a, b) }
        }
        val locale = facilitator.mainLocale
        val old = personal
        if (old == null || old.locale != locale || old.words.toList() != found.keys.toList() || old.freqs.toList() != found.values.toList())
            personal = WordList(locale, found.keys.toTypedArray(), found.values.toIntArray(), BooleanArray(found.size))
        Log.i(TAG, "${found.size} personal words in ${(System.nanoTime() - start) / 1000} us")
        warmUp(facilitator.locales)
    }

    private const val PERSONAL_REFRESH_MS = 10_000L
    private const val PERSONAL_SECOND_LOOK_MS = 3_000L
    /** where the user's own words stand on the 0-255 scale: a common word is 150 to 200 */
    private const val SAVED_FREQUENCY = 150
    private const val CONTACT_FREQUENCY = 125
    private const val TYPED_FREQUENCY = 125

    /** true once the word lists of all [locales] that have a dictionary are loaded */
    internal fun isReady(locales: Collection<Locale>) = locales.all { lists.containsKey(it) || it in missing }

    private val loadLock = Any()

    /** the most frequent words of the main dictionary, cached as text (also used by TastaCompletions) */
    internal fun loadWords(context: Context, locale: Locale): WordList? = synchronized(loadLock) { loadWordsLocked(context, locale) }

    private fun loadWordsLocked(context: Context, locale: Locale): WordList? {
        val dictFile = mainDictFile(context, locale) ?: return null
        // named by the dictionary's content, not its file date: the app extracts its dictionaries again after every
        // update, and building the list again takes minutes for Romanian (completions are weaker until it is done)
        val cache = File(context.noBackupFilesDir, "glide_${locale.toLanguageTag()}_${dictFile.length()}_c${contentCrc(dictFile)}_2.txt")
        if (cache.isFile) {
            val w = ArrayList<String>(MAX_WORDS)
            val f = ArrayList<Int>(MAX_WORDS)
            val o = ArrayList<Boolean>(MAX_WORDS)
            cache.forEachLine { line ->
                val parts = line.split('\t')
                if (parts.size >= 3) { w.add(parts[0]); f.add(parts[1].toInt()); o.add(parts[2] == "1") }
            }
            return WordList(locale, w.toTypedArray(), f.toIntArray(), o.toBooleanArray())
        }
        // iterate the binary dictionary once, keep the most frequent words, cache them as text
        val dict = BinaryDictionary(dictFile.absolutePath, 0, dictFile.length(), false, locale, Dictionary.TYPE_MAIN, false)
        val all = ArrayList<Triple<String, Int, Boolean>>(200_000)
        try {
            var token = 0
            val t0 = System.currentTimeMillis()
            if (readAllWords(dict, all)) {
                Log.i(TAG, "read ${all.size} words of $locale in one walk in ${System.currentTimeMillis() - t0} ms")
            } else {
            // word, probability and flags only: getNextWordProperty also reads every n-gram (minutes for Romanian)
            do {
                val next = dict.getNextWordLight(token)
                if (!next.mIsNotAWord && next.mProbability > 0 && next.mWord.isNotEmpty()
                        && next.mWord.all { isWordChar(it) })
                    all.add(Triple(next.mWord, next.mProbability, next.mIsPossiblyOffensive))
                token = next.mNextToken
            } while (token != 0)
            Log.i(TAG, "read ${all.size} words of $locale in ${System.currentTimeMillis() - t0} ms")
            }
        } finally {
            dict.close()
        }
        all.sortByDescending { it.second }
        val kept = all.take(MAX_WORDS)
        context.noBackupFilesDir.listFiles { f -> f.name.startsWith("glide_${locale.toLanguageTag()}_") }?.forEach { it.delete() }
        runCatching { cache.bufferedWriter().use { out -> kept.forEach { out.write("${it.first}\t${it.second}\t${if (it.third) 1 else 0}\n") } } }
        return WordList(locale, Array(kept.size) { kept[it].first }, IntArray(kept.size) { kept[it].second },
            BooleanArray(kept.size) { kept[it].third })
    }

    /**
     * the words that can make the list, in dictionary order, from one walk of the dictionary in native code: only
     * those frequent enough to be among the [MAX_WORDS] most frequent (the rest would be cut below anyway). False if
     * the dictionary format cannot do it.
     */
    private fun readAllWords(dict: BinaryDictionary, out: ArrayList<Triple<String, Int, Boolean>>): Boolean {
        val histogram = dict.getAllWords(-1) ?: return false
        // the lowest probability that keeps 10 % more words than needed (some are dropped below: not letters)
        var min = 1
        var count = 0
        for (p in 255 downTo 1) {
            count += histogram[p]
            if (count >= MAX_WORDS + MAX_WORDS / 10) { min = p; break }
        }
        while (true) {
            out.clear()
            val packed = dict.getAllWords(min) ?: return false
            var i = 0
            while (i < packed.size) {
                val head = packed[i]
                val length = head ushr 16
                val word = String(packed, i + 1, length)
                i += 1 + length
                if (word.all { isWordChar(it) })
                    out.add(Triple(word, head and 0xFF, (head shr 8) and 1 == 1))
            }
            if (out.size >= MAX_WORDS || min <= 1) return true
            min = maxOf(1, min - 10)
        }
    }

    /** letters, the vowel signs of Indian scripts, and what is written inside words without a key of its own */
    private fun isWordChar(c: Char) = c.isLetter() || isMark(c) || isSilent(c)
    private fun isMark(c: Char) = c.category == CharCategory.NON_SPACING_MARK || c.category == CharCategory.COMBINING_SPACING_MARK
    private fun isSilent(c: Char) = c == '-' || c == '\'' || c == '\u2019' || c == '\u200c' || c == '\u200d'

    private fun contentCrc(file: File): Long {
        val crc = java.util.zip.CRC32()
        file.inputStream().use { input ->
            val buffer = ByteArray(1 shl 16)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                crc.update(buffer, 0, n)
            }
        }
        return crc.value
    }

    private fun mainDictFile(context: Context, locale: Locale): File? {
        val (extracted, assets) = DictionaryFactory.getAvailableDictsForLocale(locale, context, false)
        extracted.filter { it.name.startsWith(Dictionary.TYPE_MAIN) }
            .sortedBy { !it.name.endsWith(DictionaryInfoUtils.USER_DICTIONARY_SUFFIX) }
            .firstOrNull()?.let { return it }
        val asset = assets.firstOrNull { it.startsWith(Dictionary.TYPE_MAIN + "_") } ?: return null
        return DictionaryInfoUtils.extractAssetsDictionary(asset, locale, context)
    }

    // ------------------------------------------------------------------ keyboard

    /** the letter keys of a keyboard; the shifted keyboard has the same map */
    private class KeyMap(keyboard: Keyboard, locale: Locale) {
        val chars = CharArray(MAX_KEYS)
        val x = FloatArray(MAX_KEYS)
        val y = FloatArray(MAX_KEYS)
        var count = 0
        val keyWidth = max(1, keyboard.mMostCommonKeyWidth).toFloat()
        val keyHeight = max(1, keyboard.mMostCommonKeyHeight).toFloat()
        val sideways get() = keyWidth > keyHeight * 1.2f
        /** letters on long press -> their key */
        private val popups = HashMap<Char, Int>()
        private val cache = HashMap<Char, IntArray?>()

        init {
            for (key in keyboard.sortedKeys) {
                val c = letter(key.code, locale) ?: continue
                if (count >= MAX_KEYS || indexOf(c) >= 0) continue
                chars[count] = c
                x[count] = key.x + key.width / 2f
                y[count] = key.y + key.height / 2f
                count++
            }
            for (key in keyboard.sortedKeys) {
                val k = indexOf(letter(key.code, locale) ?: continue)
                if (k >= 0) key.popupKeys?.forEach { p -> letter(p.mCode, locale)?.let { popups.putIfAbsent(it, k) } }
            }
        }

        private fun letter(code: Int, locale: Locale): Char? {
            if (code <= 0 || code > 0xFFFF || !code.toChar().let { it.isLetter() || isMark(it) }) return null
            return code.toChar().toString().lowercase(locale)[0]
        }

        fun sameAs(o: KeyMap) = count == o.count && keyWidth == o.keyWidth && chars.contentEquals(o.chars)
                && x.contentEquals(o.x) && y.contentEquals(o.y)

        private fun indexOf(c: Char): Int {
            for (i in 0 until count) if (chars[i] == c) return i
            return -1
        }

        /** the keys a swipe passes for [c]: its own, those of its plain form (ș: s, ß: ss, æ: ae), the one it is on when
         *  held. Empty: nothing to pass (a hyphen, an accent without a key). Null: it can't be swiped on this keyboard. */
        fun keysFor(c: Char): IntArray? = cache.getOrPut(c) { find(c) }

        private fun find(c: Char): IntArray? {
            indexOf(c).let { if (it >= 0) return intArrayOf(it) }
            if (isSilent(c)) return IntArray(0)
            if (TastaTune.glideFold) {
                PLAIN[c]?.let { plain ->
                    val k = plain.map { indexOf(it) }
                    if (k.all { it >= 0 }) return k.toIntArray()
                }
            }
            val base = TastaText.strip(c.toString()).firstOrNull()
            if (base != null && base != c) indexOf(base).let { if (it >= 0) return intArrayOf(it) }
            if (TastaTune.glideFold) popups[c]?.let { return intArrayOf(it) }
            return if (isMark(c)) IntArray(0) else null
        }
    }

    private const val MAX_KEYS = 64

    /** letters that are not a plain letter with an accent */
    private val PLAIN = mapOf('ß' to "ss", 'æ' to "ae", 'œ' to "oe", 'ø' to "o", 'đ' to "d", 'ð' to "d", 'þ' to "th", 'ł' to "l",
        'ı' to "i", 'ħ' to "h", 'ŋ' to "n", 'ŧ' to "t", 'ə' to "e", 'ς' to "σ", 'ъ' to "ь", 'ґ' to "г", 'щ' to "ш", 'э' to "е")

    /** each word's key sequence, grouped by first and last key */
    private class WordIndex(val map: KeyMap, val list: WordList) {
        /** word index -> key indices (consecutive duplicates removed) */
        val wordKeys = arrayOfNulls<ByteArray>(list.words.size)
        /** (first key * 64 + last key) -> word indices */
        val buckets = HashMap<Int, IntArray>()
        private val paths = HashMap<Int, FloatArray>()

        init {
            val tmp = HashMap<Int, ArrayList<Int>>()
            val seq = ByteArray(MAX_KEYS)
            for (i in list.words.indices) {
                var n = 0
                var ok = true
                for (ch in list.words[i].lowercase(list.locale)) {
                    val ks = map.keysFor(ch)
                    if (ks == null || n + ks.size > MAX_KEYS) { ok = false; break }
                    for (k in ks) if (n == 0 || seq[n - 1].toInt() != k) seq[n++] = k.toByte()
                }
                if (!ok || n == 0) continue
                wordKeys[i] = seq.copyOf(n)
                tmp.getOrPut(seq[0] * MAX_KEYS + seq[n - 1]) { ArrayList() }.add(i)
            }
            tmp.forEach { (k, v) -> buckets[k] = v.toIntArray() }
        }

        fun idealPath(word: Int): FloatArray = synchronized(paths) {
            paths.getOrPut(word) {
                val keys = wordKeys[word]!!
                val xs = FloatArray(keys.size) { map.x[keys[it].toInt()] }
                val ys = FloatArray(keys.size) { map.y[keys[it].toInt()] }
                resample(xs, ys, keys.size)
            }
        }
    }

    // ------------------------------------------------------------------ decoding

    /**
     * Suggestions for the swipe in [pointers] in all [locales] (the main language first), or an empty result while the
     * word lists are loading. [preferred] is the language being typed right now, if that is clear.
     * [nextWords] are the dictionaries' predictions for the previous word, used as a context bonus.
     */
    @JvmStatic
    fun suggest(pointers: InputPointers, ngramContext: NgramContext, keyboard: Keyboard,
                locales: List<Locale>, preferred: Locale?, nextWords: Collection<SuggestedWordInfo>?): SuggestionResults {
        val started = System.nanoTime()
        val results = SuggestionResults(RESULTS, ngramContext, false)
        val used = if (TastaTune.glideAllLanguages) locales else locales.take(1)
        if (!isReady(used) || wanted != used.toSet()) appContext?.let { load(it, used) }
        val active = used.mapNotNull { lists[it] }
        if (active.isEmpty()) return results
        val words = wordIndexes(keyboard, used, active) ?: return results
        val idx = words[0].map
        val count = pointers.pointerSize
        if (count < 2) return results
        // without the offset the swipes of this user always have
        val offX = TastaTouch.swipeX(idx.sideways)
        val offY = TastaTouch.swipeY(idx.sideways)
        val xs = FloatArray(count) { pointers.xCoordinates[it] + correctionX - offX * idx.keyWidth }
        val ys = FloatArray(count) { pointers.yCoordinates[it] + correctionY - offY * idx.keyHeight }
        val g = resample(xs, ys, count)
        val kw = idx.keyWidth
        val gestureLength = pathLength(xs, ys, count)

        // how close the swipe gets to every key
        val minDist = FloatArray(idx.count) { k ->
            var best = Float.MAX_VALUE
            for (i in 0 until N) best = min(best, hypot(g[2 * i] - idx.x[k], g[2 * i + 1] - idx.y[k]))
            best
        }
        // the points near every key, as bits: a word's letters must be passed in their order
        val nearPoints = LongArray(idx.count) { k ->
            var bits = 0L
            for (i in 0 until N) if (hypot(g[2 * i] - idx.x[k], g[2 * i + 1] - idx.y[k]) <= TastaTune.glideReach * kw) bits = bits or (1L shl i)
            bits
        }
        val sigmaLocation = TastaTune.glideSigmaLocation
        val sigmaShape = TastaTune.glideSigmaShape
        val sigmaEnds = TastaTune.glideSigmaEnds
        val sigmaKeys = TastaTune.glideSigmaKeys
        val startKeys = nearKeys(idx, g[0], g[1], 1.3f * kw)
        val endKeys = nearKeys(idx, g[2 * N - 2], g[2 * N - 1], 1.3f * kw)
        val gShape = normalise(g)

        val contextBonus = HashMap<String, Float>()
        nextWords?.forEachIndexed { rank, info -> contextBonus.putIfAbsent(info.word.lowercase(used[0]), CONTEXT_BONUS / (1 + rank * 0.15f)) }

        val blockOffensive = Settings.getValues()?.mBlockPotentiallyOffensive == true
        var checkedAll = 0
        val scored = ArrayList<Candidate>()
        for (index in words) {
        val list = index.list
        val languageBonus = if (active.size > 1 && list !== personal && list.locale == preferred) TastaTune.glideLanguageBonus else 0f
        var checked = 0
        loop@ for (s in startKeys) for (e in endKeys) {
            val bucket = index.buckets[s * MAX_KEYS + e] ?: continue
            for (w in bucket) {
                val keys = index.wordKeys[w] ?: continue
                // single-key words are taps, not swipes
                if (keys.size < 2) continue
                var near = true
                var left = -1L
                for (k in keys) {
                    if (TastaTune.glideInOrder) {
                        val here = nearPoints[k.toInt()] and left
                        if (here == 0L) { near = false; break }
                        left = -1L shl here.countTrailingZeroBits()
                    } else if (minDist[k.toInt()] > 1.1f * kw) { near = false; break }
                }
                if (!near) continue
                if (++checked > (if (TastaTune.glideInOrder) MAX_CANDIDATES else 4000)) break@loop
                val path = index.idealPath(w)
                val idealLength = pathLength(path)
                if (idealLength > 0 && (gestureLength / idealLength < 0.45f || gestureLength / idealLength > 2.6f)) continue
                var loc = 0f
                for (i in 0 until N) loc += hypot(g[2 * i] - path[2 * i], g[2 * i + 1] - path[2 * i + 1])
                loc /= N * kw
                val wShape = normalise(path)
                var shape = 0f
                for (i in 0 until N) shape += hypot(gShape[2 * i] - wShape[2 * i], gShape[2 * i + 1] - wShape[2 * i + 1])
                shape /= N
                val dStart = hypot(g[0] - path[0], g[1] - path[1]) / kw
                val dEnd = hypot(g[2 * N - 2] - path[2 * N - 2], g[2 * N - 1] - path[2 * N - 1]) / kw
                val word = list.words[w]
                // how far the swipe stays from the letters themselves
                var missed = 0f
                if (sigmaKeys > 0) for (k in keys) { val d = minDist[k.toInt()] / kw; missed += d * d }
                var logp = -(loc * loc) / (2 * sigmaLocation * sigmaLocation) -
                        (dStart * dStart + dEnd * dEnd) / (2 * sigmaEnds * sigmaEnds) -
                        (shape * shape) / (2 * sigmaShape * sigmaShape) -
                        (if (sigmaKeys > 0) missed / (2 * sigmaKeys * sigmaKeys) else 0f) +
                        0f
                val shapeScore = logp
                logp += TastaTune.glideFrequency * list.freqs[w] + languageBonus
                contextBonus[word.lowercase(used[0])]?.let { logp += it }
                scored.add(Candidate(word, logp, list.offensive[w], index, w, shapeScore))
            }
        }
        checkedAll += checked
        }
        scored.sortByDescending { it.score }
        rescore(scored, used, preferred.takeIf { active.size > 1 }, ngramContext, nextWords)
        if (helium314.keyboard.latin.BuildConfig.DEBUG && TastaTune.glideDump) {
            val line = scored.take(40).joinToString(" ") { c ->
                val own = c.index.list === personal
                c.word + "|" + "%.2f".format(Locale.US, c.shape) +
                        "|" + c.index.list.freqs[c.number] + "|" + (if (own) "own" else c.index.list.locale.language) +
                        "|" + "%.2f".format(Locale.US, contextBonus[c.word.lowercase(used[0])] ?: 0f)
            }
            // logcat cuts lines at 4000 bytes
            Log.i("TastaGlideDump", ("${ngramContext.getNthPrevWord(1)}|${ngramContext.isNthPrevWordBeginningOfSentence(1)}|$preferred $line").take(3000))
        }
        val seen = HashSet<String>()
        var added = 0
        val offered = ArrayList<Candidate>(RESULTS)
        for (candidate in scored) {
            val (word, logp, offensive) = candidate
            if (ExcludedWords.isExcluded(word)) continue
            if (blockOffensive && offensive) continue
            if (!seen.add(word)) continue // a word of both languages
            val score = (1_000_000 + logp * 1000).toInt()
            results.add(SuggestedWordInfo(word, "", score, SuggestedWordInfo.KIND_CORRECTION,
                Dictionary.DICTIONARY_HARDCODED, SuggestedWordInfo.NOT_AN_INDEX, SuggestedWordInfo.NOT_A_CONFIDENCE))
            offered.add(candidate)
            if (++added >= RESULTS) break
        }
        last = Swipe(g, offX, offY, offered)
        if (helium314.keyboard.latin.BuildConfig.DEBUG)
            Log.d(TAG, "swipe ${count}pt start=${startKeys.map { idx.chars[it] }} end=${endKeys.map { idx.chars[it] }} " +
                    "checked=$checkedAll ${(System.nanoTime() - started) / 1000} us top=${scored.take(5).joinToString { it.word + "%.1f".format(it.score) }}")
        return results
    }

    /**
     * The best of [scored] again, with how well they follow the word before in the pair tables, in place of the
     * dictionaries' next words and the frequency. Only if all the languages have a table.
     */
    private fun rescore(scored: ArrayList<Candidate>, used: List<Locale>, preferred: Locale?, ngramContext: NgramContext,
                        nextWords: Collection<SuggestedWordInfo>?) {
        val weight = TastaTune.glideLeft
        if (weight <= 0f || scored.size < 2) return
        val languages = used.map { it.language }.distinct()
        languages.forEach { TastaPairs.prepare(it) }
        if (!languages.all { TastaPairs.isReady(it) }) return
        val left = if (ngramContext.isNthPrevWordBeginningOfSentence(1)) null
            else ngramContext.getNthPrevWord(1)?.toString()?.lowercase()?.takeIf { it.isNotEmpty() }
        // what this user wrote after that word before
        val typedBefore = HashSet<String>()
        nextWords?.forEach { if (it.sourceDict.mDictType == Dictionary.TYPE_USER_HISTORY) typedBefore.add(it.word.lowercase(used[0])) }
        val best = ArrayList<Candidate>(RESCORED)
        for (c in scored.subList(0, min(RESCORED, scored.size))) {
            val own = c.index.list === personal
            val fit = TastaPairs.fit(languages, left, c.word) ?: return
            best.add(c.copy(score = c.shape + (if (!own && c.index.list.locale == preferred) TastaTune.glideLanguageBonus else 0f)
                    + weight * (if (own) max(fit, OWN_WORD_FIT) else fit).toFloat()
                    + 0.001f * c.index.list.freqs[c.number] // the same word with and without a capital
                    + if (c.word.lowercase(used[0]) in typedBefore) TYPED_BEFORE_BONUS else 0f))
        }
        best.sortByDescending { it.score }
        scored.clear()
        scored.addAll(best)
    }
    private const val RESCORED = 40
    /** ln P of a word of the user's own: about that of the 3000th most common word */
    private const val OWN_WORD_FIT = -10.0
    private const val TYPED_BEFORE_BONUS = 1f

    /** the words of [active] and of the user on the keys of [keyboard], or null if it has no letters */
    private fun wordIndexes(keyboard: Keyboard, used: List<Locale>, active: List<WordList>): List<WordIndex>? = synchronized(this) {
        val map = KeyMap(keyboard, used[0])
        if (map.count == 0) return null
        if (keys?.sameAs(map) != true) { keys = map; indexes.clear(); personalIndex = null }
        indexes.keys.retainAll(used.toSet())
        active.map { list ->
            indexes[list.locale]?.takeIf { it.list === list } ?: WordIndex(keys!!, list).also { indexes[list.locale] = it }
        } + listOfNotNull(personal?.takeIf { it.words.isNotEmpty() && TastaTune.glidePersonal }?.let { list ->
            personalIndex?.takeIf { it.list === list } ?: WordIndex(keys!!, list).also { personalIndex = it }
        })
    }

    /** put the words on the keys before the first swipe needs them (a few tenths of a second) */
    private fun warmUp(locales: List<Locale>) {
        val keyboard = helium314.keyboard.keyboard.KeyboardSwitcher.getInstance().keyboard ?: return
        val active = locales.mapNotNull { lists[it] }
        if (locales.isEmpty() || active.isEmpty() || wanted != locales.toSet()) return
        runCatching { wordIndexes(keyboard, locales, active) }.onFailure { Log.w(TAG, "warm-up failed", it) }
    }

    private data class Candidate(val word: String, val score: Float, val offensive: Boolean, val index: WordIndex, val number: Int, val shape: Float)

    /** a swipe as it was read (without the offset [x], [y], in keys) and the words it can be */
    private class Swipe(val points: FloatArray, val x: Float, val y: Float, val words: List<Candidate>)
    @Volatile private var last: Swipe? = null

    /**
     * [word] stays in the text: if the last swipe can be it, learn how far beside its keys the finger went. The words
     * the swipe can be, with their scores, best first; null if [word] is not one of them.
     */
    @JvmStatic
    fun stays(word: String): List<Pair<String, Float>>? {
        val swipe = last ?: return null
        last = null
        val c = swipe.words.firstOrNull { it.word.equals(word, ignoreCase = true) } ?: return null
        val map = c.index.map
        val path = c.index.idealPath(c.number)
        var dx = 0f
        var dy = 0f
        for (i in 0 until N) { dx += swipe.points[2 * i] - path[2 * i]; dy += swipe.points[2 * i + 1] - path[2 * i + 1] }
        dx = dx / (N * map.keyWidth) + swipe.x
        dy = dy / (N * map.keyHeight) + swipe.y
        if (hypot(dx, dy) < MOST_BESIDE) TastaTouch.learnSwipe(map.sideways, dx, dy)
        return swipe.words.map { it.word to it.score }
    }
    /** in keys: further than this it was another word */
    private const val MOST_BESIDE = 0.8f

    private fun nearKeys(idx: KeyMap, x: Float, y: Float, radius: Float): List<Int> {
        val d = FloatArray(idx.count) { hypot(x - idx.x[it], y - idx.y[it]) }
        val nearest = d.indices.minByOrNull { d[it] } ?: return emptyList()
        return d.indices.filter { it == nearest || d[it] <= radius }
    }

    private fun pathLength(xs: FloatArray, ys: FloatArray, n: Int): Float {
        var len = 0f
        for (i in 1 until n) len += hypot(xs[i] - xs[i - 1], ys[i] - ys[i - 1])
        return len
    }

    private fun pathLength(p: FloatArray): Float {
        var len = 0f
        for (i in 1 until N) len += hypot(p[2 * i] - p[2 * i - 2], p[2 * i + 1] - p[2 * i - 1])
        return len
    }

    /** [N] points evenly spaced along the polyline, as x0,y0,x1,y1,… */
    private fun resample(xs: FloatArray, ys: FloatArray, n: Int): FloatArray {
        val out = FloatArray(2 * N)
        val total = pathLength(xs, ys, n)
        if (n == 1 || total <= 0f) {
            for (i in 0 until N) { out[2 * i] = xs[0]; out[2 * i + 1] = ys[0] }
            return out
        }
        val step = total / (N - 1)
        var seg = 1
        var segStart = 0f // distance at xs[seg-1]
        for (i in 0 until N) {
            val target = min(i * step, total)
            while (seg < n - 1 && segStart + hypot(xs[seg] - xs[seg - 1], ys[seg] - ys[seg - 1]) < target) {
                segStart += hypot(xs[seg] - xs[seg - 1], ys[seg] - ys[seg - 1])
                seg++
            }
            val segLen = hypot(xs[seg] - xs[seg - 1], ys[seg] - ys[seg - 1])
            val t = if (segLen > 0f) ((target - segStart) / segLen).coerceIn(0f, 1f) else 0f
            out[2 * i] = xs[seg - 1] + t * (xs[seg] - xs[seg - 1])
            out[2 * i + 1] = ys[seg - 1] + t * (ys[seg] - ys[seg - 1])
        }
        return out
    }

    /** centre on the centroid and scale so the larger side of the bounding box is 1 */
    private fun normalise(p: FloatArray): FloatArray {
        var cx = 0f; var cy = 0f
        var minX = Float.MAX_VALUE; var maxX = -Float.MAX_VALUE; var minY = Float.MAX_VALUE; var maxY = -Float.MAX_VALUE
        for (i in 0 until N) {
            val x = p[2 * i]; val y = p[2 * i + 1]
            cx += x; cy += y
            minX = min(minX, x); maxX = max(maxX, x); minY = min(minY, y); maxY = max(maxY, y)
        }
        cx /= N; cy /= N
        val scale = max(max(maxX - minX, maxY - minY), 1f)
        return FloatArray(2 * N) { if (it % 2 == 0) (p[it] - cx) / scale else (p[it] - cy) / scale }
    }
}
