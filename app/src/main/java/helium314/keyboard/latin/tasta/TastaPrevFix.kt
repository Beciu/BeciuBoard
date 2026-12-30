// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.latin.tasta

import helium314.keyboard.latin.DictionaryFacilitator
import helium314.keyboard.latin.dictionary.Dictionary
import helium314.keyboard.latin.LastComposedWord
import helium314.keyboard.latin.NgramContext
import helium314.keyboard.latin.suggestions.SuggestedWords
import helium314.keyboard.latin.suggestions.SuggestedWordInfo
import helium314.keyboard.latin.suggestions.Suggest
import kotlin.math.ln

/**
 * Tasta: fixes the previous word once the next one is typed, like Gboard.
 *
 * Some words can only be told apart by the word that follows them: "Sa dus" is "S-a dus", "Sa mergem" is
 * "Să mergem"; "aceasta e" stays, "aceasta carte" is "această carte". When a word is finished with a space,
 * the word before it may be swapped for another spelling of the same letters (diacritics and hyphens only,
 * never other letters) when the dictionary has the new pair and not the old one, and the word before that
 * doesn't speak against it.
 *
 * Only words the keyboard decided are touched: not a suggestion the user picked, not a word they undid or keep.
 */
object TastaPrevFix {
    class Committed(
        @JvmField val word: String,
        @JvmField val typed: String,
        @JvmField val variants: List<String>,
        @JvmField val fixable: Boolean,
        /** the keyboard respelled what was typed (sami -> să-mi, in -> în) */
        @JvmField val respelled: Boolean = false,
        /** left as typed, with the words one slip away that were on offer (te: the, tu, de) */
        @JvmField val slips: List<String> = emptyList(),
        /** the keyboard decided this word (not a suggestion the user picked, not a word they keep as typed) */
        @JvmField val decided: Boolean = false,
        /** the keyboard corrected what was typed: the words of the main dictionaries on offer, with the decoder's scores */
        @JvmField val alternatives: List<Alternative> = emptyList(),
        /** a chat abbreviation the keyboard left as typed (pt, tre): what it stands for. Not one the user picked. */
        @JvmField val meaning: List<String>? = null,
        /** where its keys were hit */
        @JvmField val taps: TastaTaps? = null,
        /** it was swiped and nobody picked it: the words the swipe can be, with their scores */
        @JvmField val swiped: List<Pair<String, Float>>? = null,
    )

    class Alternative(@JvmField val word: String, @JvmField val score: Int, @JvmField val language: String?)

    /** the last word committed, with the other spellings that were on offer for what was typed */
    @JvmStatic var last: Committed? = null
        private set

    @JvmStatic
    @JvmOverloads
    fun record(word: String, typed: String, suggestions: SuggestedWords?, commitType: Int, taps: TastaTaps? = null) {
        if (TastaTune.touchOffsets) taps?.learn(typed, word)
        val swiped = helium314.keyboard.latin.tasta.glide.TastaGlide.stays(word)
        val fixable = (commitType == LastComposedWord.COMMIT_TYPE_DECIDED_WORD
                || commitType == LastComposedWord.COMMIT_TYPE_USER_TYPED_WORD)
                && typed.isNotEmpty() && !ExcludedWords.isKeptAsTyped(typed)
        val variants = LinkedHashSet<String>()
        if (fixable && suggestions != null) {
            for (i in 0 until suggestions.size) {
                val info = suggestions.getInfo(i)
                if (info.isEmoji) continue
                val w = info.word
                if (w.equals(word, ignoreCase = true) || !TastaText.isDiacriticVariant(typed, w) || isMisspelt(w)) continue
                variants.add(w)
            }
        }
        val respelled = commitType == LastComposedWord.COMMIT_TYPE_DECIDED_WORD && typed.isNotEmpty()
                && TastaText.isSpellingVariant(typed, word) && !typed.equals(word, ignoreCase = true)
        val slips = LinkedHashSet<String>()
        if (fixable && suggestions != null && word == typed && typed.all { it.isLetter() }) {
            for (i in 0 until suggestions.size) {
                val info = suggestions.getInfo(i)
                if (info.isEmoji || info.isKindOf(SuggestedWordInfo.KIND_SHORTCUT)) continue
                val w = info.word
                if (w.equals(typed, ignoreCase = true) || !w.all { it.isLetter() || it == '\'' }
                        || TastaText.isDiacriticVariant(typed, w) || TastaText.nearMissDistance(typed, w) > 1) continue
                slips.add(w)
            }
        }
        val alternatives = ArrayList<Alternative>()
        if (TastaTune.prevNearMiss && commitType == LastComposedWord.COMMIT_TYPE_DECIDED_WORD && suggestions != null
                && typed.isNotEmpty() && !typed.equals(word, ignoreCase = true)) {
            for (i in 0 until suggestions.size) {
                val info = suggestions.getInfo(i)
                if (info.isEmoji || info.sourceDict.mDictType != Dictionary.TYPE_MAIN
                        || !info.word.all { it.isLetter() || it == '\'' || it == '-' }) continue
                alternatives.add(Alternative(info.word, info.score, info.sourceDict.mLocale?.language))
            }
        }
        last = Committed(word, typed, variants.toList(), fixable && variants.isNotEmpty(), respelled, slips.toList(), fixable, alternatives,
            if (commitType != LastComposedWord.COMMIT_TYPE_MANUAL_PICK && commitType != LastComposedWord.COMMIT_TYPE_CANCEL_AUTO_CORRECT
                && word == typed) ExcludedWords.textingMeaning(typed) else null, taps,
            swiped.takeIf { commitType == LastComposedWord.COMMIT_TYPE_USER_TYPED_WORD || commitType == LastComposedWord.COMMIT_TYPE_DECIDED_WORD })
    }

    /** spellings no Romanian word has, kept in the dictionary from subtitles: â first or last (sâ), î- (î-mi) */
    private val MISSPELT = Regex("^â|â$|â-|-â|^î-")
    private fun isMisspelt(w: String) = MISSPELT.containsMatchIn(w.lowercase())

    /** a variant much rarer than the word it would replace is noise in the dictionary */
    private const val RARER_LIMIT = 80
    /** a pair that exists but is this much weaker than the variant's pair is a look-alike leftover (să dus / s-a dus) */
    private const val WEAK_PAIR_MARGIN = 60
    /** a next word this much more common in another language belongs to that language */
    private const val OTHER_LANGUAGE_MARGIN = 60
    /** a word one slip away must be this common in the next word's language to replace what was typed */
    private const val SLIP_MIN_FREQUENCY = 120
    /** and the word before it this much more common in that language than elsewhere */
    private const val LEFT_LANGUAGE_MARGIN = 40

    @JvmStatic
    fun forget() {
        last = null
    }

    /** a word changed after the next one was typed: [typed] after [head] became [corrected] */
    private class LateFix(val typed: String, val corrected: String, val head: String, val time: Long, var deleting: Boolean = false)
    private val lateFixes = ArrayDeque<LateFix>()
    private const val LATE_FIX_KEPT_MS = 120_000L
    private const val LATE_FIX_HEAD = 40

    /**
     * [typed] was changed late and [fixText] now stands at the end of [text]. Remembered for a while: there is no undo chip
     * for it, so somebody who meant what they typed deletes the word and types it again ([retyped]).
     */
    @JvmStatic
    fun rememberLateFix(typed: String, fixText: String, following: String?, text: CharSequence?) {
        val corrected = if (following == null) fixText else fixText.removeSuffix(" $following")
        // diacritics and hyphens aren't: people leave them out also when they mean them (sa vina, deleted, sa mearga)
        if (typed.isEmpty() || typed.equals(corrected, ignoreCase = true) || text == null || !text.endsWith(fixText) || TastaText.isSpellingVariant(typed, corrected)) return
        lateFixes.addLast(LateFix(typed.lowercase(), corrected, text.toString().removeSuffix(fixText).takeLast(LATE_FIX_HEAD),
            android.os.SystemClock.elapsedRealtime()))
        if (lateFixes.size > 4) lateFixes.removeFirst()
    }

    /** the user deletes something */
    @JvmStatic
    fun onDelete() = lateFixes.forEach { it.deleting = true }

    /** [typed] stands at the end of [text], where it was changed before the user deleted it: what it was changed to, or null */
    @JvmStatic
    fun retyped(typed: String, text: CharSequence?): String? {
        if (lateFixes.isEmpty() || typed.isEmpty() || text == null || !text.endsWith(typed)) return null
        val now = android.os.SystemClock.elapsedRealtime()
        lateFixes.removeAll { now - it.time > LATE_FIX_KEPT_MS }
        val head = text.toString().removeSuffix(typed).takeLast(LATE_FIX_HEAD)
        val fix = lateFixes.lastOrNull { it.deleting && it.typed == typed.lowercase() && it.head == head } ?: return null
        lateFixes.remove(fix)
        return fix.corrected
    }

    class Fix(@JvmField val deleteCount: Int, @JvmField val text: String)

    /**
     * [prev] was swiped and the word after it, [current], is known now: the word that fits both the swipe and its
     * neighbours best (how son can -> how soon can). Null if that is the one that stands there.
     */
    @JvmStatic
    fun fixSwiped(dictionaries: DictionaryFacilitator, before: CharSequence?, prev: Committed?, current: Committed?): Fix? {
        val t = TastaPerf.start()
        val result = fixSwipedNow(dictionaries, before, prev, current)
        TastaPerf.end("pf-swiped", t)
        return result
    }

    private fun fixSwipedNow(dictionaries: DictionaryFacilitator, before: CharSequence?, prev: Committed?, current: Committed?): Fix? {
        val weight = TastaTune.glideRight
        val words = prev?.swiped ?: return null
        if (weight <= 0f || TastaTune.glideLeft <= 0f || current == null || before == null || ' ' in current.word || current.word.isEmpty()) return null
        val tail = prev.word + " " + current.word
        if (!standsAtEnd(before, tail)) return null
        val shown = betterSwiped(dictionaries, prev, words, current.word, weight) ?: return null
        return Fix(tail.length, shown + " " + current.word)
    }

    private fun standsAtEnd(text: CharSequence, tail: String) =
        text.endsWith(tail) && (text.length == tail.length || text[text.length - tail.length - 1].isWhitespace())

    /**
     * The same while [next] has just been swiped and isn't in the text yet: [before] ends with the last word and a space.
     * That word stays open: it is looked at again when [next] is finished, which may be another word by then.
     */
    @JvmStatic
    fun fixSwipedBefore(dictionaries: DictionaryFacilitator, before: CharSequence?, next: String): Fix? {
        val prev = last ?: return null
        val words = prev.swiped ?: return null
        val weight = TastaTune.glideRight
        if (weight <= 0f || TastaTune.glideLeft <= 0f || before == null || next.isEmpty() || ' ' in next || !standsAtEnd(before, prev.word + " ")) return null
        val shown = betterSwiped(dictionaries, prev, words, next, weight) ?: return null
        rememberLateFix(prev.typed, shown, null, before.toString().removeSuffix(prev.word + " ") + shown)
        last = Committed(shown, prev.typed, emptyList(), false, swiped = words)
        return Fix(prev.word.length + 1, "$shown ")
    }

    private fun betterSwiped(dictionaries: DictionaryFacilitator, prev: Committed, words: List<Pair<String, Float>>, nextWord: String, weight: Float): String? {
        if (ExcludedWords.isKeptAsTyped(prev.word)) return null
        val languages = dictionaries.languages.distinct()
        if (!languages.all { TastaPairs.isReady(it) }) return null
        val next = nextWord.lowercase()
        val now = words.firstOrNull { it.first.equals(prev.word, ignoreCase = true) } ?: return null
        var best = now.first
        var most = now.second + weight * (TastaPairs.fit(languages, now.first.lowercase(), next) ?: return null)
        for ((word, score) in words) {
            if (word.equals(prev.word, ignoreCase = true)) continue
            // no word fits before the next one better than this: most words are out without reading their pairs
            val limit = TastaPairs.mostLogProbability(languages, word, next) ?: return null
            if (score + weight * maxOf(limit, TastaPairs.fit(languages, null, next) ?: return null) <= most) continue
            val v = score + weight * (TastaPairs.fit(languages, word.lowercase(), next) ?: return null)
            if (v > most) { most = v; best = word }
        }
        if (best == now.first) return null
        val capital = prev.word[0].isUpperCase() && !now.first[0].isUpperCase()
        val shown = if (capital) best.replaceFirstChar { it.uppercaseChar() } else best
        if (TastaTune.glideDump) android.util.Log.i("TastaPrevFix", "swiped ${prev.word} -> $shown before $next")
        return shown
    }

    /**
     * The previous word left as typed, swapped for a word one slip away (TastaTwoSlips.oneSlip) when the word before
     * and the word after make that one far likelier: P(word | left) * P(next | word), counted in subtitles (TastaPairs),
     * beats what was typed by [TastaTune.realWordMargin]. A slip is rare, so the evidence must be strong.
     * Names (a capital typed in the middle of a sentence) are never touched. Null to leave the word.
     */
    private fun rwTrace(typed: String, msg: () -> String) {
        if (TastaTune.traceWords.isNotEmpty() && typed.lowercase() in TastaTune.traceWords.split('|'))
            android.util.Log.i("TastaPrevFix", "rwtrace $typed: ${msg()}")
    }
    private fun rwNo(why: String, typed: String): String? { rwTrace(typed) { "no at $why" }; return null }

    private fun realWord(dictionaries: DictionaryFacilitator, head: String, prev: Committed, nextWord: String?): String? {
        val t = TastaPerf.start()
        val result = realWordNow(dictionaries, head, prev, nextWord)
        TastaPerf.end("pf-realWord", t)
        return result
    }

    private fun realWordNow(dictionaries: DictionaryFacilitator, head: String, prev: Committed, nextWord: String?): String? {
        // a word left as typed, or respelled by the keyboard (ti -> ți, saud -> s-aud: maybe "to", "said" was meant)
        rwTrace(prev.typed) { "enter word=${prev.word} decided=${prev.decided} next=$nextWord" }
        // a capital the keyboard added (mae -> Mae) is no correction of the letters
        val asTyped = if (TastaTune.realWordCapital) prev.word.equals(prev.typed, ignoreCase = true) else prev.word == prev.typed
        if (!TastaTune.realWord || !prev.decided || !asTyped && !prev.respelled) return rwNo("1", prev.typed)
        val typed = prev.typed
        if (typed.length < 2 || !typed.all { it.isLetter() } || typed.drop(1).any { it.isUpperCase() }) return rwNo("2", prev.typed)
        if (nextWord != null && !nextWord.all { it.isLetter() || it == '\'' || it == '\u2019' || it == '-' }) return rwNo("3", prev.typed)
        // short for something, on purpose ('Tis better)
        if (head.isNotEmpty() && head.last() in "'\u2019") return rwNo("apostrophe", prev.typed)
        val trimmed = head.trimEnd()
        // a new line starts a new sentence too (a list, a message typed line by line)
        val newLine = '\n' in head.substring(trimmed.length)
        val sentenceStart = trimmed.isEmpty() || trimmed.last() in ".!?" || newLine
        if (typed[0].isUpperCase() && !sentenceStart) return rwNo("4", prev.typed)
        val languages = dictionaries.languages
        languages.forEach { TastaPairs.prepare(it); TastaCompletions.prepare(java.util.Locale.forLanguageTag(it)) }
        if (languages.isEmpty() || languages.any { !TastaPairs.isReady(it) }) return rwNo("5", prev.typed)
        // what was typed must be a word the table knows: an unknown word is for autocorrect, not for this
        if (!prev.respelled && languages.all { TastaPairs.count(it, typed) <= 0 }) return rwNo("6", prev.typed)
        val left = if (!newLine && trimmed.isNotEmpty() && trimmed.last().isLetter())
            trimmed.split(' ', '\n', '\t').last().trim('"', '(', '\'').lowercase().ifEmpty { null } else null
        val next = nextWord?.lowercase()
        // left as typed among words of the other language: strayWord decides, it asks for more
        if (prev.word == typed && mixedIn(languages, left, typed.lowercase(), next)) return rwNo("mixed in", prev.typed)
        // at the end of a sentence only the word before speaks, so there must be one, and the new word must be of
        // its language (biletul de retur. stays: "de" is Romanian, "return" is not)
        val leftLanguage = if (next != null) null else {
            if (left == null) return rwNo("7", prev.typed)
            TastaPairs.mainLanguage(languages, left) ?: return rwNo("8", prev.typed)
        }
        fun score(w: String): Double? {
            val a = TastaPairs.bestLogProbability(languages, left, w) ?: return null
            if (next == null) return a
            val b = TastaPairs.bestLogProbability(languages, w, next) ?: return null
            return a + b
        }
        // what was typed, or one of its respellings that a later step may pick (Nu mia zis: mi-a, not mai)
        val now = (prev.variants.mapNotNull { score(it.lowercase()) } + listOfNotNull(score(typed.lowercase()), score(prev.word.lowercase()))).maxOrNull()
            ?: return rwNo("11", prev.typed)
        // a typed word of the left word's language stays in that language (de retur e: not "return")
        val leftMain = left?.let { TastaPairs.mainLanguage(languages, it) }
        val typedFitsLeft = leftMain != null && TastaPairs.mainLanguage(languages, typed.lowercase()) == leftMain
        // what was typed never follows the word before nor precedes the word after (want yo on): weaker evidence is enough
        // for a word that does both (you)
        fun pairs(a: String, b: String) = languages.maxOf { TastaPairs.pairCount(it, a, b) }
        val unseen = TastaTune.realWordUnseenMargin < TastaTune.realWordMargin && left != null && next != null
            && pairs(left, typed.lowercase()) == 0L && pairs(typed.lowercase(), next) == 0L
        // the same where a sentence starts and only the word after speaks (Eh was: He)
        val unseenStart = left == null && next != null && pairs(typed.lowercase(), next) == 0L
        val found = ArrayList<Triple<String, Double, Float>>() // word, score, how much the other evidence must agree
        for (c in TastaTwoSlips.oneSlip(typed, languages)) {
            if (c.equals(typed, ignoreCase = true) || c.equals(prev.word, ignoreCase = true) || !c.all { it.isLetter() }) continue
            // a final s added or dropped is grammar (he never listens), which word pairs can't judge
            val lc = c.lowercase()
            val lt = typed.lowercase()
            if (lc == lt + "s" || lt == lc + "s") continue
            // nor a first letter added or dropped (her cup and -> her up and): a stray tap before a word is rare
            val sc = TastaText.strip(c)
            val st = TastaText.strip(typed)
            if (sc.length == st.length + 1 && sc.substring(1) == st || st.length == sc.length + 1 && st.substring(1) == sc) continue
            // nor a typed final vowel dropped (spalata: spălată, not spălat; riscanti: riscanți, not riscant): gender and
            // number endings are grammar too; a doubled last letter (saa, dee) is still a slip
            if (TastaTune.realWordKeepsFinalVowel && st.length == sc.length + 1 && st.startsWith(sc) && st.last() in "aeiou"
                    && st[st.length - 2] != st.last()) continue
            if (leftLanguage != null && TastaPairs.mainLanguage(languages, c) != leftLanguage) continue
            if (typedFitsLeft && TastaPairs.mainLanguage(languages, c.lowercase()) != leftMain) continue
            // two very common words (am / a, se / de) differ in grammar, which word pairs can't judge (Am fost / A fost),
            // unless the word now there is of the other language than the words around it (used ți doing -> to;
            // only a word the keyboard respelled: a word typed as is in the other language was meant, la mall și)
            val crossLanguage = prev.respelled && leftMain != null && TastaPairs.mainLanguage(languages, lc) == leftMain
                && TastaPairs.mainLanguage(languages, prev.word.lowercase()) != leftMain
                && (next == null || TastaPairs.mainLanguage(languages, next) == leftMain)
            if (!crossLanguage && minOf(languages.maxOf { TastaPairs.count(it, typed) }, languages.maxOf { TastaPairs.count(it, c) }) >= COMMON_WORD_COUNT) {
                val common = commonWordScore(languages, left, prev, lc, next, now) ?: continue
                rwTrace(prev.typed) { "common $c ${"%.2f".format(common)} vs now ${"%.2f".format(now)}" }
                found.add(Triple(c, common, TastaTune.realWordCommonAgreement))
                continue
            }
            // most candidates are out even if the next word fits them as well as it can: no need to read their line of pairs
            val least = now + minOf(TastaTune.realWordCrossMargin, TastaTune.realWordUnseenMargin, TastaTune.realWordMargin)
            val most = (TastaPairs.bestLogProbability(languages, left, lc) ?: continue) +
                if (next == null) 0.0 else TastaPairs.mostLogProbability(languages, lc, next) ?: continue
            if (most <= least) continue
            val s = score(c.lowercase()) ?: continue
            rwTrace(prev.typed) { "cand $c ${"%.2f".format(s)} vs now ${"%.2f".format(now)} cross=$crossLanguage" }
            // both neighbours of the other language: weaker evidence is enough (She și a -> is, used ți doing -> to)
            if (crossLanguage && s <= now + TastaTune.realWordCrossMargin) continue
            val margin = if (unseen && pairs(left!!, lc) > 0 && pairs(lc, next!!) > 0) TastaTune.realWordUnseenMargin
                else if (unseenStart && pairs(lc, next!!) >= UNSEEN_START_PAIRS) TastaTune.realWordStartMargin
                else TastaTune.realWordMargin
            if (!crossLanguage && s <= now + margin) continue
            found.add(Triple(c, s, if (crossLanguage) 0f else TastaTune.realWordAgreement))
        }
        if (found.isEmpty()) return null
        found.sortByDescending { it.second }
        // everything that speaks for each word, in one score, must be for the change too: the neighbours alone made
        // "ai încărcat" încercat, "a stors" store. out/loop-scripts/jt4.py: a quarter fewer correct words changed
        val asIs = if (!TastaTune.realWordVeto) null else (prev.variants + typed + prev.word).mapNotNull {
            TastaChannel.realWordScore(typed, it.lowercase(), true, languages, left, next) }.maxOrNull()
        val own = ownWord(dictionaries, languages, typed)
        val (w, bestScore) = found.take(if (TastaTune.realWordNextBest) 3 else 1).firstOrNull { (c, _, agreement) ->
            val changed = if (asIs == null) null else TastaChannel.realWordScore(typed, c.lowercase(), false, languages, left, next)
                ?.plus(prev.taps?.evidence(typed, c) ?: 0f)
            val ok = asIs == null || changed == null || changed >= asIs + agreement + own
            if (!ok) rwNo("veto $c", prev.typed)
            ok
        } ?: return null
        if (helium314.keyboard.latin.BuildConfig.DEBUG)
            android.util.Log.i("TastaPrevFix", "realWord $left [$typed -> $w] $next: ${"%.2f".format(now)} -> ${"%.2f".format(bestScore)}")
        return if (typed[0].isUpperCase()) w.replaceFirstChar { it.uppercaseChar() } else w
    }

    /**
     * Two very common words (Eh was: He, tom un ne: nu) are only swapped inside one language and on strong evidence: the
     * other word fits both neighbours far better, or what was typed never stands beside either of them. The score of [c]
     * then, or null. out/loop-scripts/rs4.py: 19 % of such slips fixed, 12 of 188000 correct words changed, none of 7300
     * in mixed text.
     */
    private fun commonWordScore(languages: Collection<String>, left: String?, prev: Committed, c: String, next: String?, now: Double): Double? {
        if (!TastaTune.realWordCommon || next == null) return null
        val own = if (languages.size == 2) ownLanguage(languages, prev.typed.lowercase(), TastaTune.strayWordLanguageRatio) else null
        var best: Double? = null
        for (language in languages) {
            if (own != null && language != own || TastaPairs.count(language, c) < COMMON_WORD_COUNT) continue
            val s = (TastaPairs.logProbability(language, left, c) ?: continue) + (TastaPairs.logProbability(language, c, next) ?: continue)
            if (best != null && s <= best) continue
            if (s <= now + TastaTune.realWordCommonMargin) {
                if (s <= now + TastaTune.realWordCommonUnseenMargin || left == null
                    || TastaPairs.pairCount(language, left, c) < 3 || TastaPairs.pairCount(language, c, next) < 3) continue
                val forms = (prev.variants + prev.typed + prev.word).map { it.lowercase() }
                if (languages.any { l -> forms.any { TastaPairs.pairCount(l, left, it) > 0 || TastaPairs.pairCount(l, it, next) > 0 } }) continue
            }
            best = s
        }
        return best
    }

    /**
     * A hyphen the keyboard added ([shown], not typed) that fits the words around it worse than the same letters without
     * one ([TastaChannel.spellingScore]): Il voi -> Îl, not I-l; că tie îți -> ție, not ți-e; No baseball -> No, not N-o.
     * The forms of [SHORT_FORMS] (s-a, mi-a) have their own rule. Null to leave it.
     */
    private fun addedHyphen(dictionaries: DictionaryFacilitator, head: String, prev: Committed, shown: String, nextWord: String?): String? {
        val t = TastaPerf.start()
        val result = addedHyphenNow(dictionaries, head, prev, shown, nextWord)
        TastaPerf.end("pf-addedHyphen", t)
        return result
    }

    private fun addedHyphenNow(dictionaries: DictionaryFacilitator, head: String, prev: Committed, shown: String, nextWord: String?): String? {
        if (!TastaTune.addedHyphen || !prev.decided || '-' !in shown || '-' in prev.typed || !prev.typed.all { it.isLetter() }) return null
        if (Suggest.typesDiacritics() || !TastaText.isSpellingVariant(prev.typed, shown) || bare(shown.lowercase()) in SHORT_FORMS) return null
        if (nextWord != null && !nextWord.all { it.isLetter() || it == '\'' || it == '\u2019' || it == '-' }) return null
        val languages = dictionaries.languages
        if (languages.isEmpty() || languages.any { !TastaPairs.isReady(it) }) return null
        // laptopul, weekendul are written both ways: the one typed stays
        if (TastaTune.keepJoinedArticle && shown.replace("-", "").equals(prev.typed, ignoreCase = true) && shown.substringAfterLast('-').lowercase() in ARTICLES) {
            val joined = TastaPairs.count(RO, prev.typed.lowercase())
            if (joined >= TastaTune.keepJoinedCount && joined * 2 >= TastaPairs.count(RO, shown.lowercase())) return prev.typed
        }
        val trimmed = head.trimEnd()
        val left = if ('\n' !in head.substring(trimmed.length) && trimmed.isNotEmpty() && trimmed.last().isLetter())
            trimmed.split(' ', '\n', '\t').last().trim('"', '(', '\'').lowercase().ifEmpty { null } else null
        val next = nextWord?.lowercase()
        val typed = prev.typed.lowercase()
        val others = LinkedHashSet<String>()
        for (w in prev.variants + prev.word + typed) others.add(w.lowercase())
        val key = bare(typed)
        for (language in languages) {
            TastaCompletions.prepare(java.util.Locale.forLanguageTag(language))
            TastaCompletions.exact(language, key)?.let { others.add(it.first.lowercase()) }
        }
        val now = TastaChannel.spellingScore(shown.lowercase(), true, false, languages, left, next) ?: return null
        var best: String? = null
        var bestScore = now + TastaTune.addedHyphenMargin
        for (w in others) {
            if ('-' in w || isMisspelt(w) || languages.maxOf { TastaPairs.count(it, w) } < TastaTune.addedHyphenCount) continue
            val score = TastaChannel.spellingScore(w, false, w == typed, languages, left, next) ?: continue
            rwTrace(prev.typed) { "hyphen $w ${"%.2f".format(score)} vs $shown ${"%.2f".format(now)}" }
            if (score > bestScore) { best = w; bestScore = score }
        }
        val w = best ?: return null
        if (helium314.keyboard.latin.BuildConfig.DEBUG)
            android.util.Log.i("TastaPrevFix", "addedHyphen $left [$typed: $shown -> $w] $next: ${"%.2f".format(now)} -> ${"%.2f".format(bestScore)}")
        return if (shown[0].isUpperCase()) w.replaceFirstChar { it.uppercaseChar() } else w
    }

    /** a word mixed in on purpose (drank bere all day) must not become one that never stands there (drank were) */
    private fun seenBetween(language: String, left: String?, w: String, next: String) =
        (left == null || TastaPairs.pairCount(language, left, w) > 0) && TastaPairs.pairCount(language, w, next) > 0

    /**
     * How much more evidence it takes to change a word this user uses (saved, a contact, typed three times): the rarer it
     * is for everybody else, the more. 0 for a word they don't use, and for common words, where it says nothing.
     */
    private fun ownWord(dictionaries: DictionaryFacilitator, languages: Collection<String>, typed: String): Float {
        if (!TastaTune.ownWords || !dictionaries.isOwnWord(typed)) return 0f
        val share = TastaPairs.bestLogProbability(languages, null, typed.lowercase()) ?: return TastaTune.ownWordMost
        val most = (ln(OWN_WORD_SHARE) - share).toFloat().coerceIn(0f, TastaTune.ownWordMost)
        if (helium314.keyboard.latin.BuildConfig.DEBUG) android.util.Log.i("TastaPrevFix", "own word $typed +${"%.1f".format(most)}")
        return most
    }
    /** the share a word has in what somebody types who used it three times lately (ow1.py) */
    private const val OWN_WORD_SHARE = 5e-4

    /** [slip] stands between [left] and [next] in [language], and clearly likelier than what was typed (drank bere all: not were) */
    private fun slipFits(languages: Collection<String>, language: String, left: String, typed: String, slip: String, next: String): Boolean {
        if (!TastaTune.slipFits || typed.length < 3 || !TastaPairs.isReady(language)) return true
        if (!seenBetween(language, left, slip, next)) return false
        fun score(l: String, w: String): Double? = TastaPairs.logProbability(l, left, w)?.let { a ->
            TastaPairs.logProbability(l, w, next)?.let { a + it } }
        val now = languages.mapNotNull { score(it, typed) }.maxOrNull() ?: return true
        return (score(language, slip) ?: return true) - now >= mixedMargin(languages, listOf(typed), TastaTune.strayWordMargin)
    }

    /**
     * how much likelier another word must be: people mix in content words on purpose (some bere with my friends), hardly
     * ever little ones (te, un), so for a little word [small] is enough. out/loop-scripts/xl4.py
     */
    private fun mixedMargin(languages: Collection<String>, words: List<String>, small: Float): Float {
        val little = words.any { w -> w.length < 3 || languages.any { (TastaPairs.logProbability(it, null, w) ?: -99.0) > ln(LITTLE_WORD_SHARE) } }
        return if (little) small else maxOf(small, TastaTune.strayContentMargin)
    }
    /** the share of the 200th most common word */
    private const val LITTLE_WORD_SHARE = 0.0006

    /** [word] is of the other language than the words around it (drank bere all day): often mixed in on purpose */
    private fun mixedIn(languages: Collection<String>, left: String?, word: String, next: String?): Boolean {
        // one or two letters are a slip (movie os frightening, tell hr you're), not a word mixed in
        if (!TastaTune.strayWord || languages.size != 2 || next == null || word.length < 3) return false
        val own = ownLanguage(languages, word, TastaTune.strayWordLanguageRatio) ?: return false
        val around = ownLanguage(languages, next, TastaTune.strayWordLanguageRatio) ?: return false
        return own != around && (left == null || ownLanguage(languages, left, TastaTune.strayWordLanguageRatio) == around)
    }

    /** words people put into a sentence of the other language on purpose */
    private val CONNECTING = ("sau dar deci ca ba nu da hai gata bine si sa iar ma mai so and ok like well just no yes because or if then").split(' ').toHashSet()

    /** the last words of [head], at most four, of the sentence being written */
    private fun lastWords(head: String): List<String> {
        val start = head.takeLast(80).let { if (it.length < head.length) it.substringAfter(' ') else it }
        return start.substring(start.indexOfLast { it in ".!?\n" } + 1).split(' ').map { it.trim { c -> !c.isLetter() }.lowercase() }
            .filter { it.isNotEmpty() }.takeLast(4)
    }

    /** how much more [w] is a word of [language] than of [other], -6 to 6; 0 for a word neither knows (a name) */
    private fun leaning(language: String, other: String, w: String): Double {
        if (TastaPairs.count(language, w) < 5 && TastaPairs.count(other, w) < 5) return 0.0
        val a = TastaPairs.logProbability(language, null, w) ?: return 0.0
        val b = TastaPairs.logProbability(other, null, w) ?: return 0.0
        return (a - b).coerceIn(-6.0, 6.0)
    }

    /** the one of two [languages] that uses [w] more than [ratio] times as often as the other */
    private fun ownLanguage(languages: Collection<String>, w: String, ratio: Float): String? {
        val main = TastaPairs.mainLanguage(languages, w) ?: return null
        val other = languages.first { it != main }
        val a = TastaPairs.logProbability(main, null, w) ?: return null
        val b = TastaPairs.logProbability(other, null, w) ?: return null
        return if (a - b > ln(ratio.toDouble())) main else null
    }

    /**
     * a typo that became a word of the other language between words of one language (You raee going: râde -> are; I
     * can ese the: este -> see). On all recorded runs (out/loop-scripts/xl2.py): 9 fixed, 0 broken.
     */
    private fun strayCorrection(dictionaries: DictionaryFacilitator, head: String, prev: Committed, nextWord: String): String? {
        val t = TastaPerf.start()
        val result = strayCorrectionNow(dictionaries, head, prev, nextWord)
        TastaPerf.end("pf-strayCorrection", t)
        return result
    }

    private fun strayCorrectionNow(dictionaries: DictionaryFacilitator, head: String, prev: Committed, nextWord: String): String? {
        if (!TastaTune.strayCorrection || !prev.decided) return null
        val typed = prev.typed
        val lower = typed.lowercase()
        if (lower.length < 3 || !lower.all { it in 'a'..'z' } || typed.drop(1).any { it.isUpperCase() }) return null
        // a word left as typed was meant (un call când poți): strayWord looks at those
        if (typed.equals(prev.word, ignoreCase = true) || TastaText.isSpellingVariant(typed, prev.word) || !nextWord.all { it.isLetter() } || nextWord.length < 2) return null
        val trimmed = head.trimEnd()
        val sentenceStart = trimmed.isEmpty() || trimmed.last() in ".!?" || '\n' in head.substring(trimmed.length)
        if (typed[0].isUpperCase() && !sentenceStart) return null // a name
        val languages = dictionaries.languages
        if (languages.size != 2 || languages.any { !TastaPairs.isReady(it) }) return null
        if (!sentenceStart && !trimmed.last().isLetter()) return null
        val left = if (sentenceStart) null
            else trimmed.split(' ', '\n', '\t').last().trim('"', '(', '\'').lowercase().ifEmpty { null }
        val next = nextWord.lowercase()
        val around = ownLanguage(languages, next, TastaTune.strayWordLanguageRatio) ?: return null
        if (left != null && ownLanguage(languages, left, TastaTune.strayWordLanguageRatio) != around) return null
        val now = prev.word.lowercase()
        // a word the pair tables don't have (hedere) is no word of this language either
        val nowLanguage = ownLanguage(languages, now, TastaTune.strayWordLanguageRatio)
        if (nowLanguage == around || nowLanguage == null && TastaPairs.count(around, now) > 0) return null
        fun score(language: String, w: String): Double? {
            val a = TastaPairs.logProbability(language, left, w) ?: return null
            return a + (TastaPairs.logProbability(language, w, next) ?: return null)
        }
        val nowScore = languages.mapNotNull { score(it, now) }.maxOrNull() ?: return null
        var best: String? = null
        var bestScore = nowScore + mixedMargin(languages, listOf(now), TastaTune.strayCorrectionMargin)
        for (c in TastaTwoSlips.candidates(typed, listOf(around))) {
            val lc = c.word.lowercase()
            if (!lc.all { it.isLetter() || it == '\'' } || TastaPairs.count(around, lc) < TastaTune.strayWordCount) continue
            if (ownLanguage(languages, lc, 2f) != around || !seenBetween(around, left, lc, next)) continue
            val s = (score(around, lc) ?: continue) - TastaTune.strayCorrectionSlip * (c.slips - 1)
            rwTrace(typed) { "strayc $lc ${"%.2f".format(s)} vs now ${"%.2f".format(nowScore)}" }
            if (s > bestScore) { best = c.word; bestScore = s }
        }
        val w = best ?: return null
        if (helium314.keyboard.latin.BuildConfig.DEBUG)
            android.util.Log.i("TastaPrevFix", "strayCorrection $left [$typed: $now -> $w] $next: ${"%.2f".format(nowScore)} -> ${"%.2f".format(bestScore)}")
        return if (typed[0].isUpperCase()) w.replaceFirstChar { it.uppercaseChar() } else w
    }

    /**
     * a common word of the other language, left as typed, with only words of one language around it (Te boss likes: The;
     * both Tom an Mary: and). [realWord] leaves very common words alone; here the language speaks too.
     * out/loop-scripts/xl3.py: 60 % of such typos fixed, 1 % to a wrong word; 0.3 % of words mixed in on purpose changed.
     */
    private fun strayWord(dictionaries: DictionaryFacilitator, head: String, prev: Committed, nextWord: String): String? {
        val t = TastaPerf.start()
        val result = strayWordNow(dictionaries, head, prev, nextWord)
        TastaPerf.end("pf-strayWord", t)
        return result
    }

    private fun strayWordNow(dictionaries: DictionaryFacilitator, head: String, prev: Committed, nextWord: String): String? {
        if (!TastaTune.strayWord || !prev.decided) return null
        val typed = prev.typed
        val lower = typed.lowercase()
        // in / în has its own rule: inWord
        val context = TastaTune.strayContext
        if (typed.length < 2 && !(context && lower == "o") || lower == "in" || !lower.all { it in 'a'..'z' } || typed.drop(1).any { it.isUpperCase() }) return null
        if (TastaText.strip(prev.word) != lower || !nextWord.all { it.isLetter() } || nextWord.length < 2) return null
        val trimmed = head.trimEnd()
        val sentenceStart = trimmed.isEmpty() || trimmed.last() in ".!?" || '\n' in head.substring(trimmed.length)
        if (typed[0].isUpperCase() && !sentenceStart) return null // a name
        val languages = dictionaries.languages
        if (languages.size != 2 || languages.any { !TastaPairs.isReady(it) }) return null
        val left = if (sentenceStart || !trimmed.last().isLetter()) null
            else trimmed.split(' ', '\n', '\t').last().trim('"', '(', '\'').lowercase().ifEmpty { null }
        val next = nextWord.lowercase()
        fun ownLanguage(w: String) = ownLanguage(languages, w, TastaTune.strayWordLanguageRatio)
        val asIs = (prev.variants.map { it.lowercase() } + lower + prev.word.lowercase()).distinct()
        val own = ownLanguage(languages, prev.word.lowercase(), if (context) 2f else TastaTune.strayWordLanguageRatio) ?: return null
        val around = languages.first { it != own }
        if (ownLanguage(lower) == around) return null
        val nextOwn = ownLanguage(next)
        val leftOwn = left?.let { ownLanguage(it) }
        if (nextOwn == own || leftOwn == own) return null
        // a neighbour both languages know (Europe si more, Tom ca speak): the last words tell
        if ((nextOwn == null || left != null && leftOwn == null)
                && (!context || leaning(around, own, next) + lastWords(trimmed).sumOf { leaning(around, own, it) } < TastaTune.strayEvidence)) return null
        // o is a word of its own in Romanian only
        if (typed.length < 2 && own != RO) return null
        fun score(language: String, w: String): Double? {
            val a = TastaPairs.logProbability(language, left, w) ?: return null
            return a + (TastaPairs.logProbability(language, w, next) ?: return null)
        }
        val now = asIs.flatMap { w -> languages.mapNotNull { score(it, w) } }.maxOrNull() ?: return null
        var best: String? = null
        // people put little words of the other language in front on purpose (dar we can go), and connecting words anywhere
        val little = when {
            !context -> TastaTune.strayWordMargin
            lower in CONNECTING -> TastaTune.strayConnectingMargin
            left == null -> TastaTune.strayWordMargin
            else -> TastaTune.strayInsideMargin
        }
        val needed = now + mixedMargin(languages, asIs, little)
        var bestScore = Double.NEGATIVE_INFINITY
        for (c in TastaTwoSlips.oneSlip(typed, listOf(around))) {
            val lc = c.lowercase()
            val sc = TastaText.strip(lc)
            // a letter left out (not the first one), a neighbouring key or two letters swapped
            if (!c.all { it.isLetter() } || sc.length < lower.length || sc.length > lower.length && sc.substring(1) == lower) continue
            if (TastaPairs.count(around, lc) < TastaTune.strayWordCount) continue
            val seen = seenBetween(around, left, lc, next)
            if (!seen && !(context && (left != null && TastaPairs.pairCount(around, left, lc) > 0 || TastaPairs.pairCount(around, lc, next) > 0))) continue
            // where the key was hit; for a little word (dar we can go, sau you can) it only speaks against a change
            val taps = if (TastaTune.strayTaps) prev.taps?.strayEvidence(typed, c) ?: 0f else 0f
            val s = (score(around, lc) ?: continue) + if (needed - now < TastaTune.strayContentMargin) minOf(taps, 0f) else taps
            if (s <= needed + (if (seen) 0f else TastaTune.strayUnseenMargin)) continue
            rwTrace(typed) { "stray $lc ${"%.2f".format(s)} vs now ${"%.2f".format(now)}" }
            if (s > bestScore) { best = c; bestScore = s }
        }
        val w = best ?: return null
        if (helium314.keyboard.latin.BuildConfig.DEBUG)
            android.util.Log.i("TastaPrevFix", "strayWord $left [$typed -> $w] $next: ${"%.2f".format(now)} -> ${"%.2f".format(bestScore)}")
        return if (typed[0].isUpperCase()) w.replaceFirstChar { it.uppercaseChar() } else w
    }

    /**
     * When no other rule changes the word: every word one slip away against what was typed and its other spellings (mia:
     * mi-a), with everything that speaks for each in one score ([TastaChannel.realWordScore]: the cta upset -> cat).
     */
    private fun realWordByModel(dictionaries: DictionaryFacilitator, head: String, prev: Committed, nextWord: String?): String? {
        val t = TastaPerf.start()
        val result = realWordByModelNow(dictionaries, head, prev, nextWord)
        TastaPerf.end("pf-realWordByModel", t)
        return result
    }

    private fun realWordByModelNow(dictionaries: DictionaryFacilitator, head: String, prev: Committed, nextWord: String?): String? {
        if (!TastaTune.realWordModel || !prev.decided || prev.word != prev.typed && !prev.respelled) return null
        val typed = prev.typed
        if (typed.length < 2 || !typed.all { it.isLetter() } || typed.drop(1).any { it.isUpperCase() }) return null
        if (nextWord != null && !nextWord.all { it.isLetter() || it == '\'' || it == '\u2019' || it == '-' }) return null
        val trimmed = head.trimEnd()
        val newLine = '\n' in head.substring(trimmed.length)
        if (typed[0].isUpperCase() && !(trimmed.isEmpty() || trimmed.last() in ".!?" || newLine)) return null // a name
        val languages = dictionaries.languages
        if (languages.isEmpty() || languages.any { !TastaPairs.isReady(it) }) return null
        // an unknown word is for autocorrect
        if (!prev.respelled && languages.all { TastaPairs.count(it, typed) <= 0 }) return null
        val left = if (!newLine && trimmed.isNotEmpty() && trimmed.last().isLetter())
            trimmed.split(' ', '\n', '\t').last().trim('"', '(', '\'').lowercase().ifEmpty { null } else null
        val next = nextWord?.lowercase()
        // with no next word there must be one before, and the new word must be of its language (de retur: not return)
        val leftLanguage = if (next != null) null else TastaPairs.mainLanguage(languages, left ?: return null) ?: return null
        // strayWord has looked at it
        if (mixedIn(languages, left, prev.word.lowercase(), next)) return null
        val now = (prev.variants + typed + prev.word).mapNotNull {
            TastaChannel.realWordScore(typed, it.lowercase(), true, languages, left, next) }.maxOrNull() ?: return null
        var best: String? = null
        var bestScore = Double.NEGATIVE_INFINITY
        for (c in TastaTwoSlips.oneSlip(typed, languages)) {
            if (c.equals(typed, ignoreCase = true) || c.equals(prev.word, ignoreCase = true) || !c.all { it.isLetter() }) continue
            if (languages.maxOf { TastaPairs.count(it, c) } < TastaTune.realWordModelCount) continue
            if (leftLanguage != null && TastaPairs.mainLanguage(languages, c) != leftLanguage) continue
            // two letters swapped or one doubled is clearer than a wrong or missing letter
            val least = now + TastaTune.realWordModelMargin - TastaChannel.clearSlip(typed, c)
            val taps = prev.taps?.evidence(typed, c) ?: 0f
            if (next != null && (TastaChannel.realWordScore(typed, c, false, languages, left, next, atMost = true) ?: continue) + taps <= maxOf(bestScore, least)) continue
            val score = (TastaChannel.realWordScore(typed, c, false, languages, left, next) ?: continue) + taps
            rwTrace(prev.typed) { "model $c ${"%.2f".format(score)} taps ${"%.1f".format(taps)} vs now ${"%.2f".format(now)}" }
            if (score > least && score > bestScore) { best = c; bestScore = score }
        }
        val w = best ?: return null
        val own = ownWord(dictionaries, languages, typed)
        if (own > 0 && bestScore <= now + TastaTune.realWordModelMargin + own) return null
        if (helium314.keyboard.latin.BuildConfig.DEBUG)
            android.util.Log.i("TastaPrevFix", "realWordByModel $left [$typed -> $w] $next: ${"%.2f".format(now)} -> ${"%.2f".format(bestScore)}")
        return if (typed[0].isUpperCase()) w.replaceFirstChar { it.uppercaseChar() } else w
    }

    /**
     * The last word of a sentence, when . ! or ? is typed right after it: there is no next word to check it against,
     * so only the word before decides (I don't want to com. -> come). [before] ends with the word. Null to leave it.
     */
    @JvmStatic
    fun fixEnd(dictionaries: DictionaryFacilitator, before: CharSequence?, current: Committed?): Fix? {
        if (current == null || before == null || !TastaTune.realWordAtEnd || ' ' in current.word) return null
        val text = before.toString()
        if (!text.endsWith(current.word)) return null
        val head = text.substring(0, text.length - current.word.length)
        if (head.isNotEmpty() && !head.last().isWhitespace()) return null
        val replacement = realWord(dictionaries, head, current, null) ?: finalA(dictionaries, head, current, null)
            ?: addedHyphen(dictionaries, head, current, current.word, null)
            ?: realWordByModel(dictionaries, head, current, null)
            ?: (if (current.decided) hyphenSlip(dictionaries, head, current, null) else null) ?: return null
        last = Committed(replacement, current.typed, emptyList(), false)
        return Fix(current.word.length, replacement)
    }

    /**
     * The dictionary pairs of a word typed without diacritics can be copies of its diacritic form's pairs, from text
     * written without them ("as putea" for "aș putea"; as = ace). The subtitle pair table tells them apart:
     * [best] must follow-pair [next] far more often than what was typed.
     */
    private fun strippedCopy(dictionaries: DictionaryFacilitator, prev: Committed, best: String, next: String): Boolean {
        if (!TastaTune.strippedPairs || helium314.keyboard.latin.suggestions.Suggest.typesDiacritics()) return false
        if (prev.word != prev.typed || '-' in best || TastaText.strip(best.lowercase()) != prev.word.lowercase()) return false
        val languages = dictionaries.languages.filter { TastaPairs.isReady(it) }
        if (languages.isEmpty()) return false
        val bestPair = languages.maxOf { TastaPairs.pairCount(it, best, next) }
        val nowPair = languages.maxOf { TastaPairs.pairCount(it, prev.word, next) }
        return bestPair >= TastaTune.strippedPairsMin && bestPair >= nowPair * TastaTune.strippedPairsRatio
    }

    /** subtitle count above which two words are both too common to swap one for the other (am / a) */
    private const val COMMON_WORD_COUNT = 50_000L
    /** at the start of a sentence the other word must be seen this often before the next one (He was) */
    private const val UNSEEN_START_PAIRS = 100L

    /** the short Romanian words written alike without diacritics and hyphens, by what is typed */
    private val SHORT_FORMS: Map<String, List<String>> = listOf(
        listOf("sa", "să", "s-a"), listOf("ma", "mă", "m-a"), listOf("si", "și", "și-a"), listOf("ca", "că"),
        listOf("va", "vă", "v-a"), listOf("la", "l-a"), listOf("ia", "i-a"), listOf("ti", "ți"), listOf("mia", "mi-a"),
        listOf("tia", "ți-a"), listOf("nea", "ne-a"), listOf("lea", "le-a"), listOf("tea", "te-a")
    ).flatMap { group -> group.map { bare(it) to group } }.toMap()

    private fun bare(word: String) = TastaText.strip(word).replace("-", "")

    /**
     * a short Romanian word that the next word decides (secretara sa tasteze -> să, Nu mă sunat -> m-a, Și luat ->
     * Și-a): with the word before it and the next one, the subtitle word pairs make another form of the same letters
     * [TastaTune.prevShortRatio] times likelier. Only towards a form with diacritics or a hyphen: subtitles hold much
     * text written without them (sa ploua), so pairs of bare forms are no evidence against them.
     */
    private fun shortWord(dictionaries: DictionaryFacilitator, head: String, prev: Committed, current: Committed): String? {
        val t = TastaPerf.start()
        val result = shortWordNow(dictionaries, head, prev, current)
        TastaPerf.end("pf-shortWord", t)
        return result
    }

    private fun shortWordNow(dictionaries: DictionaryFacilitator, head: String, prev: Committed, current: Committed): String? {
        if (!TastaTune.prevShortWords || Suggest.typesDiacritics() || RO !in dictionaries.languages) return null
        val now = prev.word.lowercase()
        val forms = SHORT_FORMS[bare(now)] ?: return null
        if (now !in forms || prev.word.length > 1 && prev.word.all { it.isUpperCase() || it == '-' }) return null
        val next = current.word.lowercase()
        if (!current.word.all { it.isLetter() }) return null
        TastaPairs.prepare(RO)
        if (!TastaPairs.isReady(RO)) return null
        // the next word may still stand without its accents, waiting for the word after it (so tired ca as | putea)
        val nexts = nextSpellings(current)
        val left = head.trimEnd().takeIf { it.isNotEmpty() && it.last().isLetter() }
            ?.split(' ', '\n', '\t')?.last()?.trim('"', '(', '\'')?.takeIf { it.isNotEmpty() }
        fun score(form: String): Double? {
            val first = TastaPairs.logProbability(RO, left, form) ?: return null
            val second = nexts.maxOf { TastaPairs.logProbability(RO, form, it) ?: return null }
            return first + second
        }
        // a next word none of them is known to precede (sa tasteze): its ending decides (să ...eze, s-a ...at)
        if (TastaTune.shortByEnding && forms.all { f -> nexts.all { TastaPairs.pairCount(RO, f, it) < TastaTune.prevShortMinPair } }) {
            fun byEnding(form: String): Double? = TastaPairs.logProbability(RO, left, form)
                ?.let { it + (TastaFinalA.beforeEnding(form, next) ?: return null) / 100.0 }
            val asIs = byEnding(now) ?: return null
            // a word more at home in another language says nothing about Romanian endings
            if ((TastaPairs.mainLanguage(dictionaries.languages, next) ?: RO) != RO) return null
            val form = forms.maxByOrNull { byEnding(it) ?: Double.NEGATIVE_INFINITY } ?: return null
            val gain = (byEnding(form) ?: return null) - asIs
            rwTrace(prev.typed) { "ending $now -> $form gain ${"%.2f".format(gain)}" }
            if (form == now || gain < TastaTune.shortByEndingMargin || TastaTune.keepTypedHyphen && '-' in prev.typed && '-' !in form) return null
            return if (prev.word.first().isUpperCase()) form.replaceFirstChar { it.uppercaseChar() } else form
        }
        val nowScore = score(now) ?: return null
        var best: String? = null
        var bestScore = Double.NEGATIVE_INFINITY
        for (form in forms) {
            val s = score(form) ?: return null
            if (s > bestScore) { best = form; bestScore = s }
        }
        if (best == null || best == now || bare(best) == best) return null
        if (TastaTune.keepTypedHyphen && '-' in prev.typed && '-' !in best) return null
        if (nexts.maxOf { TastaPairs.pairCount(RO, best, it) } < TastaTune.prevShortMinPair) return null
        if (bestScore - nowScore < ln(TastaTune.prevShortRatio.toDouble())) return null
        return if (prev.word.first().isUpperCase()) best.replaceFirstChar { it.uppercaseChar() } else best
    }

    /**
     * longer words written alike without accents (fata / fața / față, viața / viată): the word before and the next one
     * decide together, out of the spellings that were on offer. A final a / ă alone is for [finalA].
     */
    private fun accentTwins(dictionaries: DictionaryFacilitator, head: String, prev: Committed, current: Committed): String? {
        if (!TastaTune.accentTwins || !prev.decided || Suggest.typesDiacritics() || RO !in dictionaries.languages) return null
        val typed = prev.typed.lowercase()
        val now = prev.word.lowercase()
        if (typed.length < 3 || !typed.all { it in 'a'..'z' } || !now.all { it.isLetter() } || TastaText.strip(now) != typed) return null
        if (prev.word.drop(1).any { it.isUpperCase() } || !current.word.all { it.isLetter() }) return null
        TastaPairs.prepare(RO)
        if (!TastaPairs.isReady(RO)) return null
        val nowCount = TastaPairs.count(RO, now)
        // an English word stays English (care, pare)
        if (EN in dictionaries.languages && TastaPairs.count(EN, now) > nowCount) return null
        val forms = (prev.variants.map { it.lowercase() } + typed)
            .filter { f -> f != now && f.all { it.isLetter() } && TastaText.strip(f) == typed && !isMisspelt(f)
                && !TastaText.differsOnlyInFinalA(f, now) && TastaPairs.count(RO, f) >= TastaTune.accentTwinsCount }.distinct()
        if (forms.isEmpty()) return null
        val nexts = nextSpellings(current)
        val left = head.trimEnd().takeIf { it.isNotEmpty() && it.last().isLetter() }
            ?.split(' ', '\n', '\t')?.last()?.trim('"', '(', '\'')?.takeIf { it.isNotEmpty() }
        // Fata nu, Lasă că: how often each form starts a sentence
        val atStart = head.isBlank() || head.trimEnd().last() in ".!?" || '\n' in head.substring(head.trimEnd().length)
        if (atStart) TastaStarts.prepare(RO)
        fun score(form: String): Double? {
            val first = (if (atStart) TastaStarts.logProbability(listOf(RO), null, form, true, 0.0)
                else TastaPairs.logProbability(RO, left, form)) ?: return null
            return first + nexts.maxOf { TastaPairs.logProbability(RO, form, it) ?: return null }
        }
        // the other final a / ă of the word there counts as "now" too: mașină ta is for finalA, not for masina
        val sibling = if (now.last() == 'a') now.dropLast(1) + "ă" else if (now.last() == 'ă') now.dropLast(1) + "a" else now
        val nowScore = maxOf(score(now) ?: return null, if (sibling == typed) Double.NEGATIVE_INFINITY else score(sibling) ?: Double.NEGATIVE_INFINITY)
        val best = forms.maxByOrNull { score(it) ?: Double.NEGATIVE_INFINITY } ?: return null
        // subtitles hold text without accents: a bare form needs more evidence
        val margin = if (best == typed && !atStart) TastaTune.accentTwinsBareMargin else TastaTune.accentTwinsMargin
        val gain = (score(best) ?: return null) - nowScore
        rwTrace(prev.typed) { "twins $now -> $best gain ${"%.2f".format(gain)}" }
        if (gain < margin || nexts.maxOf { TastaPairs.pairCount(RO, best, it) } < TastaTune.prevShortMinPair) return null
        return if (prev.word.first().isUpperCase()) best.replaceFirstChar { it.uppercaseChar() } else best
    }

    /** the word just typed and, where it was left without accents, its accented spellings */
    private fun nextSpellings(current: Committed): List<String> {
        val next = current.word.lowercase()
        if (!TastaTune.shortNextSpellings) return listOf(next)
        return listOf(next) + current.variants.map { it.lowercase() }.filter { v -> v.all { it.isLetter() } }
    }

    /**
     * "in" is English and, without its accent, Romanian: the next word tells them apart where the text switches language
     * (my wallet in geanta -> în geantă; la metrou în front of -> in front of). One pair must be seen
     * [TastaTune.inWordRatio] times more often than the other. Names are left alone (in Malta is both).
     */
    private fun inWord(dictionaries: DictionaryFacilitator, prev: Committed, current: Committed): String? {
        if (!TastaTune.inWord || Suggest.typesDiacritics() || !prev.typed.equals("in", ignoreCase = true)) return null
        if (RO !in dictionaries.languages || EN !in dictionaries.languages) return null
        if (!current.word.all { it.isLetter() } || !current.word.first().isLowerCase()) return null
        TastaPairs.prepare(RO)
        TastaPairs.prepare(EN)
        if (!TastaPairs.isReady(RO) || !TastaPairs.isReady(EN)) return null
        val romanian = nextSpellings(current).maxOf { TastaPairs.pairCount(RO, "în", it) }
        val english = TastaPairs.pairCount(EN, "in", current.word.lowercase())
        val now = prev.word.lowercase()
        val best = if (now == "in" && romanian >= TastaTune.prevShortMinPair && romanian >= english * TastaTune.inWordRatio) "în"
            else if (now == "în" && english >= TastaTune.prevShortMinPair && english >= maxOf(1L, romanian) * TastaTune.inWordRatio) "in"
            else return null
        return if (prev.word.first().isUpperCase()) best.replaceFirstChar { it.uppercaseChar() } else best
    }

    /** Romanian endings the dictionary also has after a hyphen (laptop-ul, weekend-uri) */
    private val ARTICLES = setOf("ul", "ului", "uri", "urile", "urilor")

    /**
     * an unknown typed word corrected to the only word one slip away (mowr -> mower), while the decoder scored a word
     * two slips away higher (more): when the word before and the next one make that word far likelier
     * ([TastaTune.prevNearMissMargin] in ln), it was meant (be mower careful -> be more careful).
     */
    /**
     * a corrected typo, looked at again with the next word: another word on offer that the typed letters, the word before
     * and the next word together speak for more (să ciesti o: cities -> citești, for learning: to -> for).
     * Simulated on recorded runs (out/loop-scripts/near3.py): 16 fixed, 0 broken of 1886 corrections.
     */
    private fun correctionByModel(dictionaries: DictionaryFacilitator, head: String, prev: Committed, nextWord: String): String? {
        val t = TastaPerf.start()
        val result = correctionByModelNow(dictionaries, head, prev, nextWord)
        TastaPerf.end("pf-correctionByModel", t)
        return result
    }

    private fun correctionByModelNow(dictionaries: DictionaryFacilitator, head: String, prev: Committed, nextWord: String): String? {
        if (TastaTune.correctionNextMargin <= 0 || prev.alternatives.isEmpty() || !nextWord.all { it.isLetter() || it == '\'' || it == '-' }) return null
        val typed = prev.typed
        val now = prev.word
        val nowKey = TastaChannel.key(now)
        val typedKey = TastaChannel.key(typed)
        if (nowKey == typedKey) return null
        val languages = dictionaries.languages
        if (languages.isEmpty() || languages.any { !TastaPairs.isReady(it) }) return null
        val nowAlternative = prev.alternatives.firstOrNull { it.word == now } ?: return null
        val trimmed = head.trimEnd()
        val left = if (trimmed.isEmpty() || !trimmed.last().isLetter() || '\n' in head.substring(trimmed.length)) null
            else trimmed.split(' ', '\n', '\t').last().trim('"', '(', '\'').lowercase().ifEmpty { null }
        val next = nextWord.lowercase()
        val nextCommon = TastaPairs.bestLogProbability(languages, null, next) ?: return null
        fun score(a: Alternative): Float? {
            val w = a.word.lowercase()
            val s = TastaChannel.score(typed, w, a.score, a === nowAlternative, false, languages, left) ?: return null
            return s + TastaTune.correctionNext * ((TastaPairs.cachedLogProbability(languages, w, next) ?: return null) - nextCommon).toFloat()
        }
        val nowScore = score(nowAlternative) ?: return null
        var best: String? = null
        var bestScore = nowScore + TastaTune.correctionNextMargin
        for (a in prev.alternatives) {
            val k = TastaChannel.key(a.word)
            if (a.score <= 0 || k == nowKey || k == typedKey || a.word.first().isUpperCase() && typed.first().isLowerCase()) continue
            val s = score(a) ?: continue
            if (s > bestScore) { best = a.word; bestScore = s }
        }
        // a word the decoder did not offer; not when the correction has just the letters typed, in another order (hsould: should)
        if (best == null && TastaTune.correctionNewMargin > 0 && typedKey.toCharArray().sorted() != nowKey.toCharArray().sorted()) {
            val offered = prev.alternatives.filter { it.score > 0 }.mapTo(HashSet()) { TastaChannel.key(it.word) }
            bestScore = nowScore + TastaTune.correctionNewMargin
            for (c in TastaTwoSlips.candidates(typed, languages)) {
                val k = TastaChannel.key(c.word)
                if (k == nowKey || k == typedKey || k in offered || c.word.first().isUpperCase() && typed.first().isLowerCase()) continue
                if (languages.maxOf { TastaPairs.count(it, c.word) } < TastaTune.correctionNewCount) continue
                val s = score(Alternative(c.word, TastaTune.correctionNewScore, null)) ?: continue
                if (s > bestScore) { best = c.word; bestScore = s }
            }
        }
        best ?: return null
        if (helium314.keyboard.latin.BuildConfig.DEBUG)
            android.util.Log.i("TastaPrevFix", "correctionByModel $left [$typed: $now -> $best] $next: ${"%.2f".format(nowScore)} -> ${"%.2f".format(bestScore)}")
        return if (now.first().isUpperCase()) best.replaceFirstChar { it.uppercaseChar() } else best
    }

    private fun hyphenSlip(dictionaries: DictionaryFacilitator, head: String, prev: Committed, nextWord: String?): String? {
        val t = TastaPerf.start()
        val result = hyphenSlipNow(dictionaries, head, prev, nextWord)
        TastaPerf.end("pf-hyphenSlip", t)
        return result
    }

    /**
     * A slip in a Romanian word that needs a hyphen, typed without it: nan semnal -> n-am, eCai mâncat: Ceai -> Ce-ai,
     * tim spus -> ți-am. Judged by both neighbours, one of which must be known beside the new word; at the end of a
     * sentence ([nextWord] null) by the word before.
     */
    private fun hyphenSlipNow(dictionaries: DictionaryFacilitator, head: String, prev: Committed, nextWord: String?): String? {
        val languages = dictionaries.languages
        if (!TastaTune.hyphenSlip || RO !in languages || Suggest.typesDiacritics()) return null
        val typed = prev.typed
        if (typed.length !in 2..12 || !typed.all { it.isLetter() } || nextWord != null && !nextWord.all { it.isLetter() || it == '-' || it == '\'' }) return null
        val trimmed = head.trimEnd()
        val sentenceStart = trimmed.isEmpty() || trimmed.last() in ".!?" || '\n' in head.substring(trimmed.length)
        if (typed[0].isUpperCase() && !sentenceStart) return null // a name
        if (typed.length > 1 && typed.all { it.isUpperCase() }) return null
        if (languages.any { !TastaPairs.isReady(it) }) return null
        val left = if (sentenceStart || !trimmed.last().isLetter()) null
            else trimmed.split(' ', '\n', '\t').last().trim('"', '(', '\'').lowercase().ifEmpty { null }
        val next = nextWord?.lowercase()
        if (next == null && left == null) return null
        val shown = prev.word.lowercase()
        val typedLetters = TastaText.strip(typed.lowercase())
        val asTyped = bare(shown) == typedLetters
        fun score(language: String, w: String): Double? {
            val a = TastaPairs.logProbability(language, left, w) ?: return null
            return if (next == null) a else a + (TastaPairs.logProbability(language, w, next) ?: return null)
        }
        val now = (languages.mapNotNull { score(it, shown) }.maxOrNull() ?: return null) + when {
            asTyped -> TastaTune.hyphenSlipTyped
            TastaTwoSlips.isOneSlipFrom(typedLetters, shown) -> -TastaTune.hyphenSlipCost
            else -> -TastaTune.hyphenSlipFar
        } + if (next == null) TastaTune.hyphenSlipEnd else 0f
        var best: String? = null
        var bestScore = now
        for ((w, sameLetters) in TastaTwoSlips.hyphenated(typedLetters)) {
            // the same letters with and without a hyphen: addedHyphen, shortWord
            if (w == shown || sameLetters && asTyped) continue
            val cost = if (sameLetters) 0f else TastaTune.hyphenSlipCost
            // most lose already with the best the word counts allow: their lines need not be read
            val before = TastaPairs.logProbability(RO, left, w) ?: continue
            if (before + (if (next == null) 0.0 else TastaPairs.mostLogProbability(listOf(RO), w, next) ?: continue) - cost <= bestScore) continue
            val seenLeft = left != null && TastaPairs.pairCount(RO, left, w) > 0
            val seenNext = next != null && TastaPairs.pairCount(RO, w, next) > 0
            if (!seenLeft && !seenNext) continue
            var s = before + (if (next == null) 0.0 else TastaPairs.logProbability(RO, w, next) ?: continue) - cost
            if (next != null && !seenNext || left != null && !seenLeft) s -= TastaTune.hyphenSlipUnseen
            rwTrace(typed) { "hyphenslip $w ${"%.2f".format(s)} vs $shown ${"%.2f".format(now)}" }
            if (s > bestScore) { best = w; bestScore = s }
        }
        val w = best ?: return null
        if (helium314.keyboard.latin.BuildConfig.DEBUG)
            android.util.Log.i("TastaPrevFix", "hyphenSlip $left [$typed: $shown -> $w] $next: ${"%.2f".format(now)} -> ${"%.2f".format(bestScore)}")
        return if (prev.word.first().isUpperCase()) w.replaceFirstChar { it.uppercaseChar() } else w
    }

    /**
     * A chat abbreviation is typed on purpose, unless a word one slip away fits its neighbours far better than what it
     * stands for (nu pt explica -> pot, am tre surori -> trei; pt tine, tre să plec stay).
     */
    private fun textingSlip(dictionaries: DictionaryFacilitator, before: CharSequence, prev: Committed, nextWord: String): Fix? {
        val meaning = prev.meaning ?: return null
        val typed = prev.typed
        if (!TastaTune.textingSlip || typed.length < 2 || !typed.all { it in 'a'..'z' }) return null
        if (!nextWord.all { it.isLetter() || it == '-' || it == '\'' }) return null
        val languages = dictionaries.languages
        languages.forEach { TastaPairs.prepare(it) }
        if (languages.isEmpty() || languages.any { !TastaPairs.isReady(it) }) return null
        val tail = prev.word + " " + nextWord
        val text = before.toString()
        if (!text.endsWith(tail)) return null
        val head = text.substring(0, text.length - tail.length)
        if (head.isNotEmpty() && !head.last().isWhitespace()) return null
        val trimmed = head.trimEnd()
        val sentenceStart = trimmed.isEmpty() || trimmed.last() in ".!?" || '\n' in head.substring(trimmed.length)
        val left = if (sentenceStart || !trimmed.last().isLetter()) null
            else trimmed.split(' ', '\n', '\t').last().trim('"', '(', '\'').lowercase().ifEmpty { null }
        val next = nextWord.lowercase()
        fun score(language: String, w: String) =
            TastaPairs.logProbability(language, left, w)?.let { a -> TastaPairs.logProbability(language, w, next)?.let { a + it } }
        val now = (meaning + typed).flatMap { w -> languages.mapNotNull { score(it, w) } }.maxOrNull() ?: return null
        val least = (TastaPairs.bestLogProbability(languages, null, next) ?: return null) + TastaTune.textingSlipLeast
        var best: String? = null
        var bestScore = Double.NEGATIVE_INFINITY
        var second = Double.NEGATIVE_INFINITY
        for (c in TastaTwoSlips.oneSlip(typed, languages)) {
            val w = c.lowercase()
            if (!c.all { it.isLetter() } || w in meaning || TastaText.strip(w) == typed || !TastaTwoSlips.isOneSlipFrom(typed, w)) continue
            for (language in languages) {
                if (TastaPairs.count(language, w) < TastaTune.textingSlipCount) continue
                if (left != null && TastaPairs.pairCount(language, left, w) <= 0 || TastaPairs.pairCount(language, w, next) < 5) continue
                val s = score(language, w) ?: continue
                val other = best == null || TastaText.strip(best) != TastaText.strip(w)
                if (s > bestScore) {
                    if (other) second = bestScore
                    best = c
                    bestScore = s
                } else if (other && s > second) second = s
            }
        }
        val w = best ?: return null
        rwTrace(typed) { "texting $w ${"%.2f".format(bestScore)} vs now ${"%.2f".format(now)} second ${"%.2f".format(second)}" }
        if (bestScore < now + TastaTune.textingSlipMargin || bestScore < second + TastaTune.textingSlipLead || bestScore < least) return null
        if (helium314.keyboard.latin.BuildConfig.DEBUG)
            android.util.Log.i("TastaPrevFix", "textingSlip $left [$typed -> $w] $next: ${"%.2f".format(now)} -> ${"%.2f".format(bestScore)}")
        return Fix(tail.length, w + " " + nextWord)
    }

    private fun neighbourSlip(dictionaries: DictionaryFacilitator, head: String, prev: Committed, nextWord: String): String? {
        val t = TastaPerf.start()
        val result = neighbourSlipNow(dictionaries, head, prev, nextWord)
        TastaPerf.end("pf-neighbourSlip", t)
        return result
    }

    /**
     * Words that explain the typed letters equally well (one slip) are told apart by the two neighbours alone: a
     * correction (Thnk you: Think -> Thank, we wnt to: won't -> want), and a word no language knows that autocorrect
     * left as typed (Ehat a -> What), which needs a word that is likely there.
     */
    private fun neighbourSlipNow(dictionaries: DictionaryFacilitator, head: String, prev: Committed, nextWord: String): String? {
        if (!TastaTune.neighbourSlip) return null
        val typed = prev.typed
        val shown = prev.word.lowercase()
        val letters = TastaText.strip(typed.lowercase())
        if (typed.length !in 2..12 || '-' in shown || !typed.all { it.isLetter() } || typed.drop(1).any { it.isUpperCase() }) return null
        if (!nextWord.all { it.isLetter() || it == '-' || it == '\'' }) return null
        val languages = dictionaries.languages
        if (languages.isEmpty() || languages.any { !TastaPairs.isReady(it) }) return null
        val asTyped = bare(shown).replace("'", "") == letters
        if (asTyped && (!TastaTune.neighbourSlipUnknown || languages.any { TastaPairs.count(it, shown) > 0 || TastaPairs.count(it, letters) > 0 })) return null
        val trimmed = head.trimEnd()
        val sentenceStart = trimmed.isEmpty() || trimmed.last() in ".!?" || '\n' in head.substring(trimmed.length)
        if (typed[0].isUpperCase() && !sentenceStart) return null // a name
        val left = if (sentenceStart || !trimmed.last().isLetter()) null
            else trimmed.split(' ', '\n', '\t').last().trim('"', '(', '\'').lowercase().ifEmpty { null }
        val next = nextWord.lowercase()
        fun score(w: String) = languages.mapNotNull { language ->
            TastaPairs.logProbability(language, left, w)?.let { a -> TastaPairs.logProbability(language, w, next)?.let { a + it } }
        }.maxOrNull()
        // needed: more than the word there now, in any of its spellings (în the: "in" was meant)
        val least = if (asTyped) (TastaPairs.bestLogProbability(languages, null, next) ?: return null) + TastaTune.neighbourSlipUnknownLeast
            else (languages.mapNotNull { TastaCompletions.exact(it, TastaText.strip(shown))?.first?.lowercase() } + prev.variants.map { it.lowercase() }
                + shown + TastaText.strip(shown)).distinct().mapNotNull { score(it) }.maxOrNull()?.let { now ->
                now + TastaTune.neighbourSlipMargin - if (TastaTwoSlips.isOneSlipFrom(letters, shown.replace("'", ""))) 0f else TastaTune.neighbourSlipFar
            } ?: return null
        val count = if (asTyped) TastaTune.neighbourSlipUnknownCount else TastaTune.neighbourSlipCount
        var best: String? = null
        var bestScore = least
        for (c in TastaTwoSlips.oneSlip(typed, languages)) {
            val w = c.lowercase()
            if (!c.all { it.isLetter() } || TastaText.strip(w) == TastaText.strip(shown) || !TastaTwoSlips.isOneSlipFrom(letters, w)) continue
            for (language in languages) {
                if (TastaPairs.count(language, w) < count) continue
                val before = TastaPairs.logProbability(language, left, w) ?: continue
                if (before + (TastaPairs.mostLogProbability(listOf(language), w, next) ?: continue) <= bestScore) continue
                if (left != null && !asTyped && TastaPairs.pairCount(language, left, w) <= 0) continue
                if (TastaPairs.pairCount(language, w, next) < (if (asTyped) 5 else 1)) continue
                val s = before + (TastaPairs.logProbability(language, w, next) ?: continue)
                rwTrace(typed) { "neighbour $w ${"%.2f".format(s)} least ${"%.2f".format(least)}" }
                if (s > bestScore) { best = c; bestScore = s }
            }
        }
        val w = best ?: return null
        if (asTyped && ownWord(dictionaries, languages, typed) > 0) return null
        if (helium314.keyboard.latin.BuildConfig.DEBUG)
            android.util.Log.i("TastaPrevFix", "neighbourSlip $left [$typed: $shown -> $w] $next: ${"%.2f".format(least)} -> ${"%.2f".format(bestScore)}")
        return if (typed[0].isUpperCase()) w.replaceFirstChar { it.uppercaseChar() } else w
    }

    /** what a lone letter stands for in chats: only those next to a, o, e or i */
    private val LETTER_MEANINGS = mapOf('s' to listOf("să", "și", "se", "is"), 'w' to listOf("with", "we", "will"), 'p' to listOf("pe"),
        'k' to listOf("că", "ca", "ok"), 'l' to listOf("îl", "la", "le", "el"), 'r' to listOf("are", "or"), 'd' to listOf("de", "the"),
        'u' to listOf("you", "un"), 'j' to listOf("just"), 'q' to listOf("cu"))

    /**
     * A lone letter that is no word, on a key next to a, o, e or i (ai de p pizza -> o, is q safe -> a, j can -> I): those
     * are the words of one letter, and both neighbours tell which one was meant. Against it speak the letter itself
     * (vitamin d is) and what it stands for in chats (e p masă: pe). out/loop-scripts/one1.py: 85 % of these slips,
     * never the wrong letter, 27 of 10800 chat letters changed.
     */
    private fun loneLetter(dictionaries: DictionaryFacilitator, head: String, prev: Committed, nextWord: String): String? {
        if (!TastaTune.loneLetter || prev.typed.length != 1 || prev.word != prev.typed) return null
        val typed = prev.typed[0].lowercaseChar()
        if (typed !in 'a'..'z' || typed in "aoei" || !nextWord.all { it.isLetter() || it == '-' || it == '\'' }) return null
        val languages = dictionaries.languages
        if (languages.isEmpty() || languages.any { !TastaPairs.isReady(it) }) return null
        val trimmed = head.trimEnd()
        val sentenceStart = trimmed.isEmpty() || trimmed.last() in ".!?" || '\n' in head.substring(trimmed.length)
        if (!sentenceStart && !trimmed.last().isLetter()) return null
        val left = if (sentenceStart) null else trimmed.split(' ', '\n', '\t').last().trim('"', '(', '\'').lowercase().ifEmpty { null }
        val next = nextWord.lowercase()
        fun score(w: String) = languages.mapNotNull { language ->
            if (TastaPairs.count(language, w) <= 0) null
            else TastaPairs.logProbability(language, left, w)?.let { a -> TastaPairs.logProbability(language, w, next)?.let { a + it } }
        }.maxOrNull()
        val least = (LETTER_MEANINGS[typed].orEmpty() + typed.toString()).mapNotNull { score(it) }.maxOrNull() ?: return null
        var best: Char? = null
        var bestScore = 0f
        for (c in "aoei") {
            if (!TastaChannel.near(typed, c)) continue
            // capitals: J can -> I can; not an initial (Mary J Blige)
            if (prev.typed[0].isUpperCase() && !sentenceStart && c != 'i') continue
            val w = c.toString()
            if (languages.none { (left == null || TastaPairs.pairCount(it, left, w) > 0) && TastaPairs.pairCount(it, w, next) > 0 }) continue
            val taps = prev.taps?.letterEvidence(typed, c)
            val margin = (if (taps == null) TastaTune.loneLetterBlindMargin else TastaTune.loneLetterMargin - taps) + ownWord(dictionaries, languages, prev.typed)
            val s = ((score(w) ?: continue) - least).toFloat() - margin
            rwTrace(prev.typed) { "letter $left [$typed -> $w] $next: ${"%.2f".format(s)} taps $taps" }
            if (s >= 0f && (best == null || s > bestScore)) { best = c; bestScore = s }
        }
        val c = best ?: return null
        if (helium314.keyboard.latin.BuildConfig.DEBUG)
            android.util.Log.i("TastaPrevFix", "loneLetter $left [${prev.typed} -> $c] $next: +${"%.2f".format(bestScore)}")
        val english = c == 'i' && "en" in languages && (RO !in languages || TastaPairs.pairCount("en", "i", next) > TastaPairs.pairCount(RO, "i", next))
        return if (english || sentenceStart && prev.typed[0].isUpperCase()) c.uppercase() else c.toString()
    }

    private fun nearMissNext(dictionaries: DictionaryFacilitator, head: String, prev: Committed, current: Committed): String? {
        val t = TastaPerf.start()
        val result = nearMissNextNow(dictionaries, head, prev, current)
        TastaPerf.end("pf-nearMissNext", t)
        return result
    }

    private fun nearMissNextNow(dictionaries: DictionaryFacilitator, head: String, prev: Committed, current: Committed): String? {
        if (!TastaTune.prevNearMiss || prev.alternatives.isEmpty()) return null
        val typed = prev.typed.lowercase()
        val now = prev.word
        if ('-' in now || osa(typed, now.lowercase()) != 1 || dictionaries.getMainDictFrequency(typed) >= 0) return null
        // the same letters in another order (siht -> shit): the letters speak for the correction, not the context
        if (typed.toCharArray().sorted() == now.lowercase().toCharArray().sorted()) return null
        if (!current.word.all { it.isLetter() }) return null
        val nowAlternative = prev.alternatives.firstOrNull { it.word == now } ?: return null
        val next = current.word.lowercase()
        val left = head.trimEnd().takeIf { it.isNotEmpty() && it.last().isLetter() }
            ?.split(' ', '\n', '\t')?.last()?.trim('"', '(', '\'')?.takeIf { it.isNotEmpty() }
        fun score(word: String, language: String?): Double? {
            if (language == null) return null
            TastaPairs.prepare(language)
            if (!TastaPairs.isReady(language)) return null
            val first = TastaPairs.logProbability(language, left, word) ?: return null
            val second = TastaPairs.logProbability(language, word, next) ?: return null
            return first + second
        }
        val nowScore = score(now, nowAlternative.language) ?: return null
        var best: String? = null
        var bestScore = nowScore + TastaTune.prevNearMissMargin
        for (a in prev.alternatives) {
            val w = a.word
            if (w.equals(now, ignoreCase = true) || w.equals(typed, ignoreCase = true) || !w.all { it.isLetter() }) continue
            if (w.first().isUpperCase() && prev.typed.first().isLowerCase()) continue
            if (a.score < nowAlternative.score * TastaTune.prevNearMissRatio || osa(typed, w.lowercase()) > 2) continue
            val s = score(w, a.language) ?: continue
            if (s >= bestScore) { best = w; bestScore = s }
        }
        best ?: return null
        return if (now.first().isUpperCase() && best.first().isLowerCase()) best.replaceFirstChar { it.uppercaseChar() } else best
    }

    /** edit distance with swapped neighbours as one edit (optimal string alignment) */
    private fun osa(a: String, b: String): Int {
        val d = Array(a.length + 1) { IntArray(b.length + 1) }
        for (i in 0..a.length) d[i][0] = i
        for (j in 0..b.length) d[0][j] = j
        for (i in 1..a.length) for (j in 1..b.length) {
            var v = minOf(d[i - 1][j] + 1, d[i][j - 1] + 1, d[i - 1][j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1)
            if (i > 1 && j > 1 && a[i - 1] == b[j - 2] && a[i - 2] == b[j - 1]) v = minOf(v, d[i - 2][j - 2] + 1)
            d[i][j] = v
        }
        return d[a.length][b.length]
    }

    /**
     * a word typed ending in an apostrophe (don') whose form with t (don't) the English pairs put before the next word
     * [TastaTune.contractionRatio] times more often than any other language's pairs put the word as typed there.
     */
    private fun contraction(prev: Committed, current: Committed): String? {
        if (!TastaTune.contractionNext || !prev.decided || prev.word != prev.typed) return null
        val typed = prev.typed
        if (typed.length < 3 || (typed.last() != '\'' && typed.last() != '\u2019') || !typed.dropLast(1).all { it.isLetter() }) return null
        val next = current.word.lowercase()
        if (!next.all { it.isLetter() || it == '\'' }) return null
        TastaPairs.prepare(EN); TastaPairs.prepare(RO)
        if (!TastaPairs.isReady(EN)) return null
        val withT = typed.dropLast(1).lowercase() + "'t"
        val english = TastaPairs.pairCount(EN, withT, next)
        if (english < TastaTune.contractionMinPair) return null
        val asTyped = maxOf(TastaPairs.pairCount(EN, typed.lowercase(), next),
            if (TastaPairs.isReady(RO)) TastaPairs.pairCount(RO, typed.lowercase(), next) else 0L)
        if (english < asTyped * TastaTune.contractionRatio) return null
        return if (typed.first().isUpperCase()) withT.replaceFirstChar { it.uppercaseChar() } else withT
    }

    private const val EN = "en"
    private const val RO = "ro"

    /**
     * the ending [stem] has before "aceasta" (seara aceasta, după această), or null when the pairs don't say. That word's
     * own ending is not settled yet when the word before it is looked at, so both of its spellings count.
     */
    private fun beforeDemonstrative(stem: String, next: String): Char? {
        val nexts = when (TastaText.strip(next.lowercase())) {
            "aceasta" -> listOf("aceasta", "această")
            "asta" -> listOf("asta")
            else -> return null
        }
        if (!TastaPairs.isReady(RO)) return null
        val a = nexts.sumOf { TastaPairs.pairCount(RO, stem + "a", it) }
        val a2 = nexts.sumOf { TastaPairs.pairCount(RO, stem + "ă", it) }
        return if (a >= 20 && a >= 5 * a2) 'a' else if (a2 >= 20 && a2 >= 5 * a) 'ă' else null
    }

    /**
     * the previous word with its final a / ă changed, if the words around it say so clearly; null to leave it.
     * [current] null: [prev] ends the sentence.
     */
    private fun finalA(dictionaries: DictionaryFacilitator, head: String, prev: Committed, current: Committed?): String? {
        val t = TastaPerf.start()
        val result = finalANow(dictionaries, head, prev, current)
        TastaPerf.end("pf-finalA", t)
        return result
    }

    private fun finalANow(dictionaries: DictionaryFacilitator, head: String, prev: Committed, current: Committed?): String? {
        rwTrace(prev.typed) { "finalA word=${prev.word} decided=${prev.decided} next=${current?.word} head=[${head.takeLast(20)}]" }
        if (!TastaTune.finalA || !prev.decided || helium314.keyboard.latin.suggestions.Suggest.typesDiacritics()) return null
        val typed = prev.typed
        if (typed.length < 3 || typed.last() != 'a' || typed.drop(1).any { it.isUpperCase() }) return null
        val word = prev.word
        if (word.length < 3 || (word.last() != 'a' && word.last() != 'ă')) return null
        if (dictionaries.preferredLocale?.language != "ro") return null
        if (current == null && !TastaTune.finalAAtEnd) return null
        if (current != null && !current.word.all { it.isLetter() || it == '-' }) return null
        val trimmed = head.trimEnd()
        val left = if (trimmed.isEmpty() || trimmed.last() in ".!?\n") null
            else trimmed.split(' ', '\n', '\t').last().trim('"', '(', '\'', ',', ';', ':').takeIf { it.isNotEmpty() && it.all { c -> c.isLetter() || c == '-' } }
        if (left == null && trimmed.isNotEmpty() && trimmed.last() !in ".!?") return null // after a comma or a number: no clear left word
        val odds = (TastaFinalA.logOdds(word, left, current?.word, current == null) ?: return null) +
            (if (current != null) TastaFinalA.nextPairOdds(word, left, current.word) else 0)
        // a capital in the middle of a sentence is a name: only the old rule
        val second = if (TastaTune.finalASecondLook && (left == null || word[0].isLowerCase())) TastaFinalA.secondLook(word, left, current?.word) else null
        val demonstrative = current?.let { beforeDemonstrative(word.lowercase().dropLast(1), it.word) }
        rwTrace(prev.typed) { "finalA odds=$odds second=$second demonstrative=$demonstrative left=$left" }
        val wanted = when {
            // this: "această" stands before its noun, so it never ends a sentence (săptămâna aceasta.)
            current == null && word.dropLast(1).equals("aceast", ignoreCase = true) -> 'a'
            demonstrative != null -> demonstrative
            second != null && second > TastaTune.finalASecondMargin -> 'ă'
            second != null && second < -TastaTune.finalASecondMargin -> 'a'
            odds > TastaTune.finalAFixMargin -> 'ă'
            odds < -TastaTune.finalAFixMargin -> 'a'
            else -> return null
        }
        if (word.last() == wanted) return null
        val target = word.dropLast(1) + wanted
        if (dictionaries.getMainDictFrequency(target.lowercase()) < 0) return null
        return target
    }

    /**
     * [prev] was committed before [current]; [before] is the text before the cursor, ending with
     * "<prev> <current>". Returns what to replace that end with, or null to leave it.
     */
    @JvmStatic
    fun fix(dictionaries: DictionaryFacilitator, before: CharSequence?, prev: Committed?, current: Committed?): Fix? {
        val t = TastaPerf.start()
        val result = fixNow(dictionaries, before, prev, current)
        TastaPerf.end("prevfix", t)
        if (current != null && TastaTune.realWord) TastaTwoSlips.prepareOneSlip(current.typed, dictionaries.languages)
        if (current != null && TastaTune.correctionNewMargin > 0 && current.alternatives.isNotEmpty() && ' ' !in current.word
                && !TastaText.isSpellingVariant(current.typed, current.word)) TastaTwoSlips.prepareCandidates(current.typed, dictionaries.languages)
        return result
    }

    private fun fixNow(dictionaries: DictionaryFacilitator, before: CharSequence?, prev: Committed?, current: Committed?): Fix? {
        // two words written together and taken apart (noone -> no one): the rules below know single words only
        if (prev != null && ' ' in prev.word && TastaTune.splitPairsStay) return null
        val byRules = fixByRules(dictionaries, before, prev, current)
        if (prev == null || current == null || before == null) return byRules
        if (!prev.decided) return byRules ?: textingSlip(dictionaries, before, prev, current.word)
        val tail = prev.word + " " + current.word
        val text = before.toString()
        if (!text.endsWith(tail)) return null
        val head = text.substring(0, text.length - tail.length)
        if (head.isNotEmpty() && !head.last().isWhitespace()) return null
        // what stands there now, after the rules
        val shown = byRules?.text?.removeSuffix(" " + current.word) ?: prev.word
        addedHyphen(dictionaries, head, prev, shown, current.word)?.let {
            return if (it == prev.word) null else Fix(tail.length, it + " " + current.word)
        }
        if (byRules != null) return byRules
        val replacement = loneLetter(dictionaries, head, prev, current.word)
            ?: strayWord(dictionaries, head, prev, current.word)
            ?: strayCorrection(dictionaries, head, prev, current.word)
            ?: realWordByModel(dictionaries, head, prev, current.word)
            ?: correctionByModel(dictionaries, head, prev, current.word)
            ?: hyphenSlip(dictionaries, head, prev, current.word)
            ?: neighbourSlip(dictionaries, head, prev, current.word) ?: return null
        return Fix(tail.length, replacement + " " + current.word)
    }

    private fun fixByRules(dictionaries: DictionaryFacilitator, before: CharSequence?, prev: Committed?, current: Committed?): Fix? {
        if (prev != null) rwTrace(prev.typed) { "fix() fixable=${prev.fixable} decided=${prev.decided} slips=${prev.slips} cur=${current?.word} before=${before?.takeLast(30)}" }
        if (prev == null || current == null || before == null || !(prev.fixable || prev.respelled || prev.slips.isNotEmpty() || prev.decided)) return null
        val tail = prev.word + " " + current.word
        val text = before.toString()
        if (!text.endsWith(tail)) return null
        val head = text.substring(0, text.length - tail.length)
        if (head.isNotEmpty() && !head.last().isWhitespace()) return null
        val next = current.word.lowercase()
        fun pair(first: String, second: String) =
            dictionaries.getNgramFrequencyInTypedLanguage(NgramContext(NgramContext.WordInfo(first.lowercase())), second)

        // a respelling that was a slip for another word (trying ti do: ți -> to; she saud that: s-aud -> said)
        if (prev.respelled) realWord(dictionaries, head, prev, current.word)?.let { replacement ->
            last = Committed(current.word, current.typed, current.variants, current.fixable, current.respelled, current.slips, current.decided, current.alternatives, taps = current.taps)
            return Fix(tail.length, replacement + " " + current.word)
        }
        // a respelling the next word speaks against may be another form of the same letters (ce sa fac: s-a fac -> să fac):
        // tried before the rules below go back to what was typed
        if (TastaTune.shortBeforeRevert && prev.respelled) (shortWord(dictionaries, head, prev, current)
                ?: inWord(dictionaries, prev, current))?.let { replacement ->
            last = Committed(current.word, current.typed, current.variants, current.fixable, current.respelled, current.slips, current.decided, current.alternatives, taps = current.taps)
            return Fix(tail.length, replacement + " " + current.word)
        }
        // the other way: a respelling into one language (Sami -> Să-mi, No -> N-o, in -> în) followed by a word that
        // only the other language has (Sami didn't, No way, in October): what was typed was meant
        if (prev.respelled) {
            // the language the word was respelled into, and how common the next word is there and elsewhere
            // (dictionaries built from subtitles hold some words of the other language: Romanian has "and", "was")
            val language = dictionaries.getFrequencyByLanguage(prev.word.lowercase()).maxByOrNull { it.value }?.key
            val nextFrequencies = dictionaries.getFrequencyByLanguage(current.word)
            val here = nextFrequencies[language] ?: -1
            val other = nextFrequencies.filterKeys { it != language }.maxByOrNull { it.value }
            // a typed word in lowercase must be a lowercase word there too (maine is not Maine: game maine later -> mâine)
            val typedLanguages = (if (TastaTune.exactTypedLanguages && prev.typed.first().isLowerCase())
                dictionaries.getExactFrequencyByLanguage(prev.typed) else dictionaries.getFrequencyByLanguage(prev.typed.lowercase())).keys
            if (language != null && other != null && other.value - here >= OTHER_LANGUAGE_MARGIN
                    && current.word.first().isLowerCase() && current.word.all { it.isLetter() || it == '\'' || it == '\u2019' }
                    // what was typed is a word of that language (in, no), or a name the keyboard split (Sami -> Să-mi);
                    // a word only missing its diacritics stays fixed (Am facut screenshot -> Am făcut screenshot)
                    && (other.key in typedLanguages || typedLanguages.isEmpty() && '-' in prev.word && '-' !in prev.typed)
                    // casa / casă are both Romanian, the English list just has "casa" too (din casă this morning)
                    && !(TastaText.differsOnlyInFinalA(prev.word, prev.typed) && language in typedLanguages)
                    && pair(prev.word, next) < 0) {
                last = Committed(current.word, current.typed, current.variants, current.fixable, current.respelled, current.slips, current.decided, current.alternatives, taps = current.taps)
                return Fix(tail.length, prev.typed + " " + current.word)
            }
        }
        // a respelling with a hyphen that never precedes the next word, though it would often if that meant nothing
        // (Sami a încercat: "Să-mi a" never occurs): the typed word was meant, a name. Să-mi spui stays.
        if (TastaTune.unpairedRespelling && prev.respelled && '-' in prev.word && '-' !in prev.typed
                && current.word.all { it.isLetter() || it == '\'' || it == '\u2019' || it == '-' }) {
            val languages = dictionaries.languages
            languages.forEach { TastaPairs.prepare(it) }
            if (languages.isNotEmpty() && languages.all { TastaPairs.isReady(it) }
                    && languages.all { TastaPairs.pairCount(it, prev.word, next) == 0L }
                    && languages.maxOf { TastaPairs.expectedPair(it, prev.word, next) } >= TastaTune.unpairedExpected) {
                last = Committed(current.word, current.typed, current.variants, current.fixable, current.respelled, current.slips, current.decided, current.alternatives, taps = current.taps)
                return Fix(tail.length, prev.typed + " " + current.word)
            }
        }
        // a word left as typed that the next word's language doesn't have (te, dor, un in English; fot, wa anywhere),
        // followed by a word clearly of one language: the word one slip away that this language pairs with the next
        // word was meant (te time -> the time, dor this -> for this). A word of that language is never touched.
        if (prev.slips.isNotEmpty() && (prev.typed.length > 1 || !TastaTune.loneLetter) && current.word.first().isLowerCase()
                && current.word.all { it.isLetter() || it == '\'' || it == '\u2019' }) {
            val typedLanguages = dictionaries.getFrequencyByLanguage(prev.typed.lowercase())
            val nextFrequencies = dictionaries.getFrequencyByLanguage(current.word)
            val language = nextFrequencies.maxByOrNull { it.value }?.key
            if (language != null && language !in typedLanguages) {
                val elsewhere = nextFrequencies.filterKeys { it != language }.values.maxOrNull() ?: -1
                // the word before must be of that language too (all te time; not I saw te dog: a switch to Romanian)
                val leftWord = head.trimEnd().takeIf { it.isNotEmpty() && it.last().isLetter() }
                    ?.split(' ', '\n', '\t')?.last()?.trim('"', '(', '\'')
                val leftFrequencies = if (leftWord.isNullOrEmpty()) emptyMap() else dictionaries.getFrequencyByLanguage(leftWord)
                val leftHere = leftFrequencies[language] ?: -1
                val leftElsewhere = leftFrequencies.filterKeys { it != language }.values.maxOrNull() ?: -1
                if (nextFrequencies.getValue(language) - elsewhere >= OTHER_LANGUAGE_MARGIN && leftHere >= 0
                        && leftHere - leftElsewhere >= LEFT_LANGUAGE_MARGIN
                        && dictionaries.getNgramFrequencyInLanguage(language, prev.typed.lowercase(), next) < 0) {
                    // in the decoder's order (dor: for before do), the first that pairs with the next word
                    val best = prev.slips.firstOrNull { s ->
                        (dictionaries.getFrequencyByLanguage(s)[language] ?: -1) >= SLIP_MIN_FREQUENCY
                                && dictionaries.getNgramFrequencyInLanguage(language, s.lowercase(), next) >= 0
                                && slipFits(dictionaries.languages, language, leftWord!!.lowercase(), prev.typed.lowercase(), s.lowercase(), next)
                    }
                    if (best != null) {
                        val replacement = if (prev.typed.first().isUpperCase()) best.replaceFirstChar { it.uppercaseChar() } else best
                        last = Committed(current.word, current.typed, current.variants, current.fixable, current.respelled, current.slips, current.decided, current.alternatives, taps = current.taps)
                        return Fix(tail.length, replacement + " " + current.word)
                    }
                }
            }
        }
        // a real word that was a slip for another one (I can't fond my -> find, have bene reading -> been): see realWord
        realWord(dictionaries, head, prev, current.word)?.let { replacement ->
            last = Committed(current.word, current.typed, current.variants, current.fixable, current.respelled, current.slips, current.decided, current.alternatives, taps = current.taps)
            return Fix(tail.length, replacement + " " + current.word)
        }
        // Fata nu: at a sentence start before the final a / ă, which only knows fața / față
        if (TastaTune.accentTwinsFirst) accentTwins(dictionaries, head, prev, current)?.let { replacement ->
            last = Committed(current.word, current.typed, current.variants, current.fixable, current.respelled, current.slips, current.decided, current.alternatives, taps = current.taps)
            return Fix(tail.length, replacement + " " + current.word)
        }
        // a final a / ă: the next word tells them apart (fața ta, mașina mea; o clipă după): see TastaFinalA
        finalA(dictionaries, head, prev, current)?.let { replacement ->
            last = Committed(current.word, current.typed, current.variants, current.fixable, current.respelled, current.slips, current.decided, current.alternatives, taps = current.taps)
            return Fix(tail.length, replacement + " " + current.word)
        }
        // an English contraction missing its t (They don' want -> don't): don' is Romanian too (don' profesor)
        contraction(prev, current)?.let { replacement ->
            last = Committed(current.word, current.typed, current.variants, current.fixable, current.respelled, current.slips, current.decided, current.alternatives, taps = current.taps)
            return Fix(tail.length, replacement + " " + current.word)
        }
        // a correction one slip away that the words around show was another, better scored one (be mower careful -> more)
        nearMissNext(dictionaries, head, prev, current)?.let { replacement ->
            last = Committed(current.word, current.typed, current.variants, current.fixable, current.respelled, current.slips, current.decided, current.alternatives, taps = current.taps)
            return Fix(tail.length, replacement + " " + current.word)
        }
        // a short word the next word decides: sa / să / s-a, ma / mă / m-a, si / și / și-a... see shortWord
        (shortWord(dictionaries, head, prev, current) ?: inWord(dictionaries, prev, current)
                ?: accentTwins(dictionaries, head, prev, current))?.let { replacement ->
            last = Committed(current.word, current.typed, current.variants, current.fixable, current.respelled, current.slips, current.decided, current.alternatives, taps = current.taps)
            return Fix(tail.length, replacement + " " + current.word)
        }
        if (!prev.fixable) return null

        val nowFrequency = dictionaries.getMainDictFrequency(prev.word.lowercase())
        val variants = prev.variants.filter { dictionaries.getMainDictFrequency(it.lowercase()) >= nowFrequency - RARER_LIMIT
            && !(TastaTune.keepTypedHyphen && '-' in prev.typed && '-' !in it) }
        val best = variants.maxByOrNull { pair(it, next) } ?: return null
        val bestNext = pair(best, next)
        if (bestNext < 0) return null
        val nowNext = pair(prev.word, next)
        // the next word already fits what is there
        if (nowNext >= 0 && bestNext - nowNext < WEAK_PAIR_MARGIN && !strippedCopy(dictionaries, prev, best, next)) return null

        // the word before must not speak against the change (sora sa vine: "sora sa" stays)
        val leftWord = head.trimEnd().takeIf { it.isNotEmpty() && it.last().isLetter() }
            ?.split(' ', '\n', '\t')?.last()?.trim('"', '(', '\'')
        if (!leftWord.isNullOrEmpty()) {
            val leftNow = pair(leftWord, prev.word.lowercase())
            val leftBest = pair(leftWord, best.lowercase())
            if (leftNow >= 0 && leftBest < 0) return null
            // casa / casă (the house / a house): the next word alone is weak evidence (poza de ieri, pisica pe care);
            // the word before must prefer the change too (o oră, o fiică)
            if (TastaText.differsOnlyInFinalA(prev.word, best) && !(leftBest >= 0 && leftBest > leftNow)) return null
        } else if (TastaText.differsOnlyInFinalA(prev.word, best) && best.endsWith('ă')) {
            return null // a noun that starts a sentence mostly has the article: Pisica pe care..., not Pisică
        }

        val replacement = if (prev.word.firstOrNull()?.isUpperCase() == true)
            best.replaceFirstChar { it.uppercaseChar() } else best
        if (replacement == prev.word) return null
        last = Committed(current.word, current.typed, current.variants, current.fixable, current.respelled, current.slips, current.decided, current.alternatives, taps = current.taps)
        return Fix(tail.length, replacement + " " + current.word)
    }
}
