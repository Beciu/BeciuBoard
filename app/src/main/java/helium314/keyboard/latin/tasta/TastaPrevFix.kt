// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.latin.tasta

import helium314.keyboard.latin.DictionaryFacilitator
import helium314.keyboard.latin.LastComposedWord
import helium314.keyboard.latin.NgramContext
import helium314.keyboard.latin.suggestions.SuggestedWords
import helium314.keyboard.latin.suggestions.SuggestedWordInfo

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
    )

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
        last = Committed(word, typed, variants.toList(), fixable && variants.isNotEmpty(), respelled, slips.toList(), fixable)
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
    private fun realWord(dictionaries: DictionaryFacilitator, head: String, prev: Committed, nextWord: String?): String? {
        // a word left as typed, or respelled by the keyboard (ti -> ți, saud -> s-aud: maybe "to", "said" was meant)
        if (!TastaTune.realWord || !prev.decided || prev.word != prev.typed && !prev.respelled) return null
        val typed = prev.typed
        if (typed.length < 2 || !typed.all { it.isLetter() } || typed.drop(1).any { it.isUpperCase() }) return null
        if (nextWord != null && !nextWord.all { it.isLetter() || it == '\'' || it == '\u2019' || it == '-' }) return null
        val trimmed = head.trimEnd()
        // a new line starts a new sentence too (a list, a message typed line by line)
        val newLine = '\n' in head.substring(trimmed.length)
        val sentenceStart = trimmed.isEmpty() || trimmed.last() in ".!?" || newLine
        if (typed[0].isUpperCase() && !sentenceStart) return null
        val languages = dictionaries.languages
        languages.forEach { TastaPairs.prepare(it); TastaCompletions.prepare(java.util.Locale.forLanguageTag(it)) }
        if (languages.isEmpty() || languages.any { !TastaPairs.isReady(it) }) return null
        // what was typed must be a word the table knows: an unknown word is for autocorrect, not for this
        if (!prev.respelled && languages.all { TastaPairs.count(it, typed) <= 0 }) return null
        val left = if (!newLine && trimmed.isNotEmpty() && trimmed.last().isLetter())
            trimmed.split(' ', '\n', '\t').last().trim('"', '(', '\'').lowercase().ifEmpty { null } else null
        val next = nextWord?.lowercase()
        // at the end of a sentence only the word before speaks, so there must be one, and the new word must be of
        // its language (biletul de retur. stays: "de" is Romanian, "return" is not)
        val leftLanguage = if (next != null) null else {
            if (left == null) return null
            TastaPairs.mainLanguage(languages, left) ?: return null
        }
        fun score(w: String): Double? {
            val a = TastaPairs.bestLogProbability(languages, left, w) ?: return null
            if (next == null) return a
            val b = TastaPairs.bestLogProbability(languages, w, next) ?: return null
            return a + b
        }
        // what was typed, or one of its respellings that a later step may pick (Nu mia zis: mi-a, not mai)
        val now = (prev.variants.mapNotNull { score(it.lowercase()) } + listOfNotNull(score(typed.lowercase()), score(prev.word.lowercase()))).maxOrNull()
            ?: return null
        // a typed word of the left word's language stays in that language (de retur e: not "return")
        val leftMain = left?.let { TastaPairs.mainLanguage(languages, it) }
        val typedFitsLeft = leftMain != null && TastaPairs.mainLanguage(languages, typed.lowercase()) == leftMain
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
            // both neighbours of the other language: weaker evidence is enough (She și a -> is, used ți doing -> to)
            if (crossLanguage && s <= now + TastaTune.realWordCrossMargin) continue
            if (!crossLanguage && s <= now + TastaTune.realWordMargin) continue
            if (best == null || s > bestScore) { best = c; bestScore = s }
        }
        val w = best ?: return null
        if (helium314.keyboard.latin.BuildConfig.DEBUG)
            android.util.Log.i("TastaPrevFix", "realWord $left [$typed -> $w] $next: ${"%.2f".format(now)} -> ${"%.2f".format(bestScore)}")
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
        val replacement = realWord(dictionaries, head, current, null) ?: finalA(dictionaries, head, current, null) ?: return null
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

    /**
     * the previous word with its final a / ă changed, if the words around it say so clearly; null to leave it.
     * [current] null: [prev] ends the sentence.
     */
    private fun finalA(dictionaries: DictionaryFacilitator, head: String, prev: Committed, current: Committed?): String? {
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
        val wanted = when {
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
            last = Committed(current.word, current.typed, current.variants, current.fixable, current.respelled, current.slips, current.decided)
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
                last = Committed(current.word, current.typed, current.variants, current.fixable, current.respelled, current.slips, current.decided)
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
                last = Committed(current.word, current.typed, current.variants, current.fixable, current.respelled, current.slips, current.decided)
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
                        last = Committed(current.word, current.typed, current.variants, current.fixable, current.respelled, current.slips, current.decided)
                        return Fix(tail.length, replacement + " " + current.word)
                    }
                }
            }
        }
        // a real word that was a slip for another one (I can't fond my -> find, have bene reading -> been): see realWord
        realWord(dictionaries, head, prev, current.word)?.let { replacement ->
            last = Committed(current.word, current.typed, current.variants, current.fixable, current.respelled, current.slips, current.decided)
            return Fix(tail.length, replacement + " " + current.word)
        }
        // a final a / ă: the next word tells them apart (fața ta, mașina mea; o clipă după): see TastaFinalA
        finalA(dictionaries, head, prev, current)?.let { replacement ->
            last = Committed(current.word, current.typed, current.variants, current.fixable, current.respelled, current.slips, current.decided)
            return Fix(tail.length, replacement + " " + current.word)
        }
        if (!prev.fixable) return null

        val nowFrequency = dictionaries.getMainDictFrequency(prev.word.lowercase())
        val variants = prev.variants.filter { dictionaries.getMainDictFrequency(it.lowercase()) >= nowFrequency - RARER_LIMIT }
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
        last = Committed(current.word, current.typed, current.variants, current.fixable, current.respelled, current.slips, current.decided)
        return Fix(tail.length, replacement + " " + current.word)
    }
}
