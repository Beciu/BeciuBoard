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
    )

    class Alternative(@JvmField val word: String, @JvmField val score: Int, @JvmField val language: String?)

    /** the last word committed, with the other spellings that were on offer for what was typed */
    @JvmStatic var last: Committed? = null
        private set

    @JvmStatic
    fun record(word: String, typed: String, suggestions: SuggestedWords?, commitType: Int) {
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
                if (info.isEmoji || info.sourceDict.mDictType != Dictionary.TYPE_MAIN || !info.word.all { it.isLetter() }) continue
                alternatives.add(Alternative(info.word, info.score, info.sourceDict.mLocale?.language))
            }
        }
        last = Committed(word, typed, variants.toList(), fixable && variants.isNotEmpty(), respelled, slips.toList(), fixable, alternatives)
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

    class Fix(@JvmField val deleteCount: Int, @JvmField val text: String)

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
        // a word left as typed, or respelled by the keyboard (ti -> ți, saud -> s-aud: maybe "to", "said" was meant)
        rwTrace(prev.typed) { "enter word=${prev.word} decided=${prev.decided} next=$nextWord" }
        if (!TastaTune.realWord || !prev.decided || prev.word != prev.typed && !prev.respelled) return rwNo("1", prev.typed)
        val typed = prev.typed
        if (typed.length < 2 || !typed.all { it.isLetter() } || typed.drop(1).any { it.isUpperCase() }) return rwNo("2", prev.typed)
        if (nextWord != null && !nextWord.all { it.isLetter() || it == '\'' || it == '\u2019' || it == '-' }) return rwNo("3", prev.typed)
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
        var best: String? = null
        var bestScore = 0.0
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
            if (!crossLanguage && minOf(languages.maxOf { TastaPairs.count(it, typed) }, languages.maxOf { TastaPairs.count(it, c) }) >= COMMON_WORD_COUNT) continue
            val s = score(c.lowercase()) ?: continue
            rwTrace(prev.typed) { "cand $c ${"%.2f".format(s)} vs now ${"%.2f".format(now)} cross=$crossLanguage" }
            // both neighbours of the other language: weaker evidence is enough (She și a -> is, used ți doing -> to)
            if (crossLanguage && s <= now + TastaTune.realWordCrossMargin) continue
            val margin = if (unseen && pairs(left!!, lc) > 0 && pairs(lc, next!!) > 0) TastaTune.realWordUnseenMargin else TastaTune.realWordMargin
            if (!crossLanguage && s <= now + margin) continue
            if (best == null || s > bestScore) { best = c; bestScore = s }
        }
        val w = best ?: return null
        // everything that speaks for each word, in one score, must not be against the change
        if (TastaTune.realWordVeto) {
            val asIs = (prev.variants + typed + prev.word).mapNotNull {
                TastaChannel.realWordScore(typed, it.lowercase(), true, languages, left, next) }.maxOrNull()
            val changed = TastaChannel.realWordScore(typed, w.lowercase(), false, languages, left, next)
            if (asIs != null && changed != null && changed < asIs) return rwNo("veto $w", prev.typed)
        }
        if (helium314.keyboard.latin.BuildConfig.DEBUG)
            android.util.Log.i("TastaPrevFix", "realWord $left [$typed -> $w] $next: ${"%.2f".format(now)} -> ${"%.2f".format(bestScore)}")
        return if (typed[0].isUpperCase()) w.replaceFirstChar { it.uppercaseChar() } else w
    }

    /**
     * A hyphen the keyboard added ([shown], not typed) that fits the words around it worse than the same letters without
     * one ([TastaChannel.spellingScore]): Il voi -> Îl, not I-l; că tie îți -> ție, not ți-e; No baseball -> No, not N-o.
     * The forms of [SHORT_FORMS] (s-a, mi-a) have their own rule. Null to leave it.
     */
    private fun addedHyphen(dictionaries: DictionaryFacilitator, head: String, prev: Committed, shown: String, nextWord: String?): String? {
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

    /**
     * When no other rule changes the word: every word one slip away against what was typed and its other spellings (mia:
     * mi-a), with everything that speaks for each in one score ([TastaChannel.realWordScore]: the cta upset -> cat).
     */
    private fun realWordByModel(dictionaries: DictionaryFacilitator, head: String, prev: Committed, nextWord: String?): String? {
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
        val now = (prev.variants + typed + prev.word).mapNotNull {
            TastaChannel.realWordScore(typed, it.lowercase(), true, languages, left, next) }.maxOrNull() ?: return null
        var best: String? = null
        var bestScore = now + TastaTune.realWordModelMargin
        for (c in TastaTwoSlips.oneSlip(typed, languages)) {
            if (c.equals(typed, ignoreCase = true) || c.equals(prev.word, ignoreCase = true) || !c.all { it.isLetter() }) continue
            if (languages.maxOf { TastaPairs.count(it, c) } < TastaTune.realWordModelCount) continue
            if (leftLanguage != null && TastaPairs.mainLanguage(languages, c) != leftLanguage) continue
            val score = TastaChannel.realWordScore(typed, c, false, languages, left, next) ?: continue
            rwTrace(prev.typed) { "model $c ${"%.2f".format(score)} vs now ${"%.2f".format(now)}" }
            if (score > bestScore) { best = c; bestScore = score }
        }
        val w = best ?: return null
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
        if (current == null || before == null || !TastaTune.realWordAtEnd) return null
        val text = before.toString()
        if (!text.endsWith(current.word)) return null
        val head = text.substring(0, text.length - current.word.length)
        if (head.isNotEmpty() && !head.last().isWhitespace()) return null
        val replacement = realWord(dictionaries, head, current, null) ?: finalA(dictionaries, head, current, null)
            ?: addedHyphen(dictionaries, head, current, current.word, null)
            ?: realWordByModel(dictionaries, head, current, null) ?: return null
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
    private fun nearMissNext(dictionaries: DictionaryFacilitator, head: String, prev: Committed, current: Committed): String? {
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
            if (w.equals(now, ignoreCase = true) || w.equals(typed, ignoreCase = true)) continue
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
        val byRules = fixByRules(dictionaries, before, prev, current)
        if (prev == null || current == null || before == null || !prev.decided) return byRules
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
        val replacement = realWordByModel(dictionaries, head, prev, current.word) ?: return null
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
            last = Committed(current.word, current.typed, current.variants, current.fixable, current.respelled, current.slips, current.decided, current.alternatives)
            return Fix(tail.length, replacement + " " + current.word)
        }
        // a respelling the next word speaks against may be another form of the same letters (ce sa fac: s-a fac -> să fac):
        // tried before the rules below go back to what was typed
        if (TastaTune.shortBeforeRevert && prev.respelled) (shortWord(dictionaries, head, prev, current)
                ?: inWord(dictionaries, prev, current))?.let { replacement ->
            last = Committed(current.word, current.typed, current.variants, current.fixable, current.respelled, current.slips, current.decided, current.alternatives)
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
                    && pair(prev.word, next) < 0) {
                last = Committed(current.word, current.typed, current.variants, current.fixable, current.respelled, current.slips, current.decided, current.alternatives)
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
                last = Committed(current.word, current.typed, current.variants, current.fixable, current.respelled, current.slips, current.decided, current.alternatives)
                return Fix(tail.length, prev.typed + " " + current.word)
            }
        }
        // a word left as typed that the next word's language doesn't have (te, dor, un in English; fot, wa anywhere),
        // followed by a word clearly of one language: the word one slip away that this language pairs with the next
        // word was meant (te time -> the time, dor this -> for this). A word of that language is never touched.
        if (prev.slips.isNotEmpty() && current.word.first().isLowerCase()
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
                    }
                    if (best != null) {
                        val replacement = if (prev.typed.first().isUpperCase()) best.replaceFirstChar { it.uppercaseChar() } else best
                        last = Committed(current.word, current.typed, current.variants, current.fixable, current.respelled, current.slips, current.decided, current.alternatives)
                        return Fix(tail.length, replacement + " " + current.word)
                    }
                }
            }
        }
        // a real word that was a slip for another one (I can't fond my -> find, have bene reading -> been): see realWord
        realWord(dictionaries, head, prev, current.word)?.let { replacement ->
            last = Committed(current.word, current.typed, current.variants, current.fixable, current.respelled, current.slips, current.decided, current.alternatives)
            return Fix(tail.length, replacement + " " + current.word)
        }
        // a final a / ă: the next word tells them apart (fața ta, mașina mea; o clipă după): see TastaFinalA
        finalA(dictionaries, head, prev, current)?.let { replacement ->
            last = Committed(current.word, current.typed, current.variants, current.fixable, current.respelled, current.slips, current.decided, current.alternatives)
            return Fix(tail.length, replacement + " " + current.word)
        }
        // an English contraction missing its t (They don' want -> don't): don' is Romanian too (don' profesor)
        contraction(prev, current)?.let { replacement ->
            last = Committed(current.word, current.typed, current.variants, current.fixable, current.respelled, current.slips, current.decided, current.alternatives)
            return Fix(tail.length, replacement + " " + current.word)
        }
        // a correction one slip away that the words around show was another, better scored one (be mower careful -> more)
        nearMissNext(dictionaries, head, prev, current)?.let { replacement ->
            last = Committed(current.word, current.typed, current.variants, current.fixable, current.respelled, current.slips, current.decided, current.alternatives)
            return Fix(tail.length, replacement + " " + current.word)
        }
        // a short word the next word decides: sa / să / s-a, ma / mă / m-a, si / și / și-a... see shortWord
        (shortWord(dictionaries, head, prev, current) ?: inWord(dictionaries, prev, current))?.let { replacement ->
            last = Committed(current.word, current.typed, current.variants, current.fixable, current.respelled, current.slips, current.decided, current.alternatives)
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
        last = Committed(current.word, current.typed, current.variants, current.fixable, current.respelled, current.slips, current.decided, current.alternatives)
        return Fix(tail.length, replacement + " " + current.word)
    }
}
