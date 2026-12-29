/*
 * Copyright (C) 2008 The Android Open Source Project
 * modified
 * SPDX-License-Identifier: Apache-2.0 AND GPL-3.0-only
 */
package helium314.keyboard.latin.suggestions

import android.text.TextUtils
import com.android.inputmethod.latin.utils.BinaryDictionaryUtils
import helium314.keyboard.compat.CompatBreakIterator
import helium314.keyboard.keyboard.Keyboard
import helium314.keyboard.keyboard.internal.keyboard_parser.getEmojiDefaultVersion
import helium314.keyboard.latin.CapsMode
import helium314.keyboard.latin.DictionaryFacilitator
import helium314.keyboard.latin.InputStyle
import helium314.keyboard.latin.NgramContext
import helium314.keyboard.latin.WordComposer
import helium314.keyboard.latin.common.ComposedData
import helium314.keyboard.latin.common.Constants
import helium314.keyboard.latin.common.InputPointers
import helium314.keyboard.latin.common.StringUtils
import helium314.keyboard.latin.define.DebugFlags
import helium314.keyboard.latin.define.DecoderSpecificConstants.SHOULD_AUTO_CORRECT_USING_NON_WHITE_LISTED_SUGGESTION
import helium314.keyboard.latin.define.DecoderSpecificConstants.SHOULD_REMOVE_PREVIOUSLY_REJECTED_SUGGESTION
import helium314.keyboard.latin.dictionary.Dictionary
import helium314.keyboard.latin.settings.Settings
import helium314.keyboard.latin.settings.SettingsValuesForSuggestion
import helium314.keyboard.latin.tasta.ExcludedWords
import helium314.keyboard.latin.tasta.TastaFinalA
import helium314.keyboard.latin.tasta.TastaTwoSlips
import helium314.keyboard.latin.tasta.TastaPairs
import helium314.keyboard.latin.tasta.TastaStarts
import helium314.keyboard.latin.tasta.TastaAnagrams
import helium314.keyboard.latin.tasta.TastaPerf
import helium314.keyboard.latin.utils.JniUtils
import helium314.keyboard.latin.tasta.TastaText
import helium314.keyboard.latin.tasta.TastaRank
import helium314.keyboard.latin.tasta.TastaTogether
import helium314.keyboard.latin.tasta.TastaTune
import helium314.keyboard.latin.tasta.TastaChannel
import helium314.keyboard.latin.tasta.TastaCompletions
import helium314.keyboard.latin.tasta.TastaNextWords
import helium314.keyboard.latin.utils.AutoCorrectionUtils
import helium314.keyboard.latin.utils.Log
import helium314.keyboard.latin.utils.BackgroundGatheringCache
import helium314.keyboard.latin.utils.TextAtCursor
import helium314.keyboard.latin.utils.WordData
import helium314.keyboard.latin.utils.useBackgroundGathering
import java.util.Locale
import kotlin.math.max
import kotlin.math.min

/**
 * This class loads a dictionary and provides a list of suggestions for a given sequence of
 * characters. This includes corrections and completions.
 */
class Suggest(private val mDictionaryFacilitator: DictionaryFacilitator) {
    private var mAutoCorrectionThreshold = 0f
    private val mPlausibilityThreshold = 0f
    private val nextWordSuggestionsCache = HashMap<NgramContext, SuggestionResults>()

    /** Tasta: the decoder's next words per last word (with when they were looked up), the most recent few hundred */
    private val lastWordPredictions = object : LinkedHashMap<String, Pair<Long, SuggestionResults>>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Pair<Long, SuggestionResults>>?) = size > 300
    }

    // cache cleared whenever LatinIME.loadSettings is called, notably on changing layout and switching input fields
    fun clearNextWordSuggestionsCache() {
        nextWordSuggestionsCache.clear()
        synchronized(lastWordPredictions) { lastWordPredictions.clear() }
    }

    /**
     * Set the normalized-score threshold for a suggestion to be considered strong enough that we
     * will auto-correct to this.
     * @param threshold the threshold
     */
    fun setAutoCorrectionThreshold(threshold: Float) {
        mAutoCorrectionThreshold = threshold
    }

    // todo: remove when InputLogic is ready
    interface OnGetSuggestedWordsCallback {
        fun onGetSuggestedWords(suggestedWords: SuggestedWords)
    }

    fun getSuggestedWords(wordComposer: WordComposer, textAtCursor: TextAtCursor?, ngramContext: NgramContext, keyboard: Keyboard,
                          settingsValuesForSuggestion: SettingsValuesForSuggestion, isCorrectionEnabled: Boolean,
                          inputStyle: InputStyle, sequenceNumber: Int): SuggestedWords {
        val t = TastaPerf.start()
        val r = getSuggestedWordsTimed(wordComposer, textAtCursor, ngramContext, keyboard, settingsValuesForSuggestion,
            isCorrectionEnabled, inputStyle, sequenceNumber)
        TastaPerf.end(if (wordComposer.isComposingWord) "suggest" else "predict", t)
        return r
    }

    private fun getSuggestedWordsTimed(wordComposer: WordComposer, textAtCursor: TextAtCursor?, ngramContext: NgramContext, keyboard: Keyboard,
                          settingsValuesForSuggestion: SettingsValuesForSuggestion, isCorrectionEnabled: Boolean,
                          inputStyle: InputStyle, sequenceNumber: Int): SuggestedWords =
        if (wordComposer.isBatchMode) {
            getSuggestedWordsForBatchInput(wordComposer, ngramContext, keyboard, settingsValuesForSuggestion,
                inputStyle, isCorrectionEnabled, sequenceNumber)
        } else {
            getSuggestedWordsForNonBatchInput(wordComposer, textAtCursor, ngramContext, keyboard, settingsValuesForSuggestion,
                inputStyle, isCorrectionEnabled, sequenceNumber)
        }

    // Retrieves suggestions for non-batch input (typing, recorrection, predictions...)
    // and calls the callback function with the suggestions.
    private fun getSuggestedWordsForNonBatchInput(wordComposer: WordComposer, textAtCursor: TextAtCursor?, ngramContext: NgramContext, keyboard: Keyboard,
                      settingsValuesForSuggestion: SettingsValuesForSuggestion, inputStyleIfNotPrediction: InputStyle,
                      isCorrectionEnabled: Boolean, sequenceNumber: Int): SuggestedWords {
        val typedWordString = wordComposer.typedWord
        // Tasta: remember that this person types diacritics (a word they typed, not one the keyboard wrote)
        if (!wordComposer.isResumed && typedWordString.isNotEmpty()) noteAccents(typedWordString)
        val resultsArePredictions = !wordComposer.isComposingWord
        val tDecoder = TastaPerf.start()
        val suggestionResults = if (typedWordString.isEmpty())
                getNextWordSuggestions(ngramContext, keyboard, inputStyleIfNotPrediction, settingsValuesForSuggestion)
            else mDictionaryFacilitator.getSuggestionResults(wordComposer.composedDataSnapshot, ngramContext, keyboard,
                settingsValuesForSuggestion, SESSION_ID_TYPING, inputStyleIfNotPrediction)
        TastaPerf.end(if (typedWordString.isEmpty()) "predict-decoder" else "decoder", tDecoder)
        var tastaLap = TastaPerf.start()
        val trailingSingleQuotesCount = StringUtils.getTrailingSingleQuotesCount(typedWordString)
        val capsMode = getCapsModeForTyping(wordComposer, keyboard)
        val suggestionsContainer = ArrayList(suggestionResults)

        // add suggestions for the "extended word" at cursor
        // using a different iterator that also includes digits and maybe more
        val extendedWord = textAtCursor?.getWordAtCursor(CompatBreakIterator.getWordInstance(keyboard.mId.locale))?.word
        if (extendedWord != null && typedWordString.isNotEmpty() && extendedWord.length > typedWordString.length) {
            // ideally we'd extendComposed data for better suggestions, but that's for later (if ever)
            val extendedWord = textAtCursor.getWordAtCursor(CompatBreakIterator.getWordInstance(keyboard.mId.locale)).word.toString()
            val altSuggestions = mDictionaryFacilitator.getSuggestionResults(ComposedData.createForWord(extendedWord), ngramContext, keyboard,
                settingsValuesForSuggestion, SESSION_ID_TYPING, inputStyleIfNotPrediction)
            val extendingPart = extendedWord.substring(0, extendedWord.length - typedWordString.length)
            altSuggestions.forEach {
                if (it.word.startsWith(extendingPart) || (it.kind == SuggestedWordInfo.KIND_SHORTCUT && it.score > 0)) {
                    it.wordToReplace = extendedWord
                    suggestionsContainer.add(it)
                }
            }
            suggestionsContainer.sortByDescending { it.score }
        }

        capitalizeAndAddTrailingSingleQuotes(suggestionsContainer, capsMode, trailingSingleQuotesCount, mDictionaryFacilitator.mainLocale)
        val capitalizedTypedWord = capitalize(typedWordString, capsMode, mDictionaryFacilitator.mainLocale)

        // store the original SuggestedWordInfo for typed word, as it will be removed
        // we may want to re-add it in case auto-correction happens, so that the original word can at least be selected
        // we check against the capitalizedTypedWord because getTransformedSuggestedWordInfoList adjusts for capsMode
        val typedWordFirstOccurrenceWordInfo = suggestionsContainer.firstOrNull { it.word == capitalizedTypedWord }
        val firstOccurrenceOfTypedWordInSuggestions = SuggestedWordInfo.removeDupsAndTypedWord(capitalizedTypedWord, suggestionsContainer)
        tastaDropOldSpellings(typedWordString, suggestionsContainer)
        // Tasta: a hyphen typed between letters is meant: never several words instead (suffering-machine: not "sufferings machine")
        val typedHyphen = TastaTune.hyphenKept && !resultsArePredictions && !wordComposer.isBatchMode && !wordComposer.hasDigits()
            && typedWordString.indexOf('-') in 1 until typedWordString.length - 1
        if (typedHyphen) suggestionsContainer.removeAll { ' ' in it.word && !it.isEmoji && !it.isKindOf(SuggestedWordInfo.KIND_SHORTCUT) }
        tastaLap = TastaPerf.lap("s01", tastaLap)
        // Tasta: two languages can offer the same next word in other case (English I, Romanian i): show it once
        if (resultsArePredictions) {
            val seen = HashSet<String>()
            suggestionsContainer.removeAll { !it.isEmoji && !seen.add(it.word.lowercase()) }
            var p = TastaPerf.start()
            tastaSentenceStartPredictions(ngramContext, suggestionsContainer)
            p = TastaPerf.lap("p1-sentencestart", p)
            tastaPredictionsAfterName(ngramContext, suggestionsContainer)
            p = TastaPerf.lap("p2-aftername", p)
            tastaPredictionFragments(ngramContext, suggestionsContainer)
            p = TastaPerf.lap("p3-fragments", p)
            tastaPredictionLanguage(ngramContext, suggestionsContainer)
            p = TastaPerf.lap("p4-language", p)
            tastaNextWordsAfterTwo(ngramContext, suggestionsContainer)
            tastaNextWordOtherReading(ngramContext, suggestionsContainer)
            TastaPerf.end("p5-aftertwo", p)
        }
        makeFirstTwoSuggestionsNonEmoji(suggestionsContainer)
        tastaLap = TastaPerf.lap("s02", tastaLap)
        // Tasta: after one or two letters an emoji only guesses at a word; the slot is better used for a word
        // (🧲 for "u", 🎂 for "la", 🇫🇷 for "fr"). From the third letter on they show as before (pizza 🍕).
        if (!resultsArePredictions && typedWordString.codePointCount(0, typedWordString.length) < TastaRank.EMOJI_MIN_LETTERS) {
            val emojis = suggestionsContainer.filter { it.isEmoji }
            if (emojis.isNotEmpty()) { suggestionsContainer.removeAll(emojis.toSet()); suggestionsContainer.addAll(emojis) }
        }
        val tastaTraced = TastaTune.traceWords.isNotEmpty() && typedWordString.lowercase() in TastaTune.traceWords.split('|')
        fun trace(stage: String) {
            if (tastaTraced) TastaPerf.event("trace $typedWordString $stage -> " + suggestionsContainer.take(3).joinToString(",") {
                it.word + "/" + (it.sourceDict.mLocale?.language ?: "") })
        }
        if (tastaTraced) TastaPerf.event("trace $typedWordString languages ${mDictionaryFacilitator.localesAndConfidences()}")
        trace("decoder")
        var tastaFirst = tastaRerank(wordComposer, capitalizedTypedWord.dropLast(trailingSingleQuotesCount), suggestionsContainer, ngramContext)
        tastaLap = TastaPerf.lap("s03", tastaLap)
        trace("s03")
        // Tasta: several proper spellings of the typed word (sa: să / s-a, ma: mă / m-a): the previous word picks one
        if (tastaPickRespellingByContext(wordComposer, capitalizedTypedWord.dropLast(trailingSingleQuotesCount), suggestionsContainer, ngramContext))
            tastaFirst = null

        val (allowsToBeAutoCorrected, hasAutoCorrectionByRules) = shouldBeAutoCorrected(
            trailingSingleQuotesCount,
            capitalizedTypedWord,
            suggestionsContainer.firstOrNull(),
            {
                val first = suggestionsContainer.firstOrNull() ?: suggestionResults.first()
                val suggestions = getNextWordSuggestions(ngramContext, keyboard, inputStyleIfNotPrediction, settingsValuesForSuggestion)
                val suggestionForFirstInContainer = suggestions.firstOrNull { it.word == first.word }
                val suggestionForTypedWord = suggestions.firstOrNull { it.word == capitalizedTypedWord }
                suggestionForFirstInContainer to suggestionForTypedWord
            },
            isCorrectionEnabled,
            wordComposer,
            suggestionResults,
            firstOccurrenceOfTypedWordInSuggestions,
            typedWordFirstOccurrenceWordInfo,
            tastaFirst,
            { tastaPairFrequency(ngramContext, it) },
            { typed, variant -> tastaTypedFitsOwnLanguage(typed, variant, ngramContext) }
        )
        tastaLap = TastaPerf.lap("s04", tastaLap)
        trace("s04")
        // Tasta: an unknown word one slip away from a single listed word (kkonw, drunkn, teleffonl) is corrected,
        // even when the decoder scored that word too low
        // (with every candidate dropped for a typed hyphen, the rules looked at one that is no longer offered)
        var hasAutoCorrection = hasAutoCorrectionByRules && !(typedHyphen && suggestionsContainer.isEmpty())
        if (!hasAutoCorrection && isCorrectionEnabled && allowsToBeAutoCorrected) {
            val near = tastaNearMiss(wordComposer, capitalizedTypedWord.dropLast(trailingSingleQuotesCount), suggestionsContainer, ngramContext)
            if (near >= 0) {
                val info = suggestionsContainer.removeAt(near)
                // keep the capital that was typed (VVor -> Vor, not vor)
                suggestionsContainer.add(0, if (capitalizedTypedWord.first().isUpperCase() && info.word.first().isLowerCase())
                    info.copy(word = info.word.replaceFirstChar { it.uppercaseChar() }) else info)
                hasAutoCorrection = true
            }
        }
        tastaLap = TastaPerf.lap("s05", tastaLap)
        trace("s05")
        // Tasta: a short word with one letter tapped twice (oo, dee, DDe, WWe) becomes the common word without it
        // (a capital tapped twice, TTom, even over the decoder's correction when the word without it is as common: Tom, not Thom)
        val typedForDoubled = capitalizedTypedWord.dropLast(trailingSingleQuotesCount)
        val doubledCapitalOver = hasAutoCorrection && TastaTune.doubledCapitalOverCorrection && typedForDoubled.length >= 2
            && typedForDoubled[0].isUpperCase() && typedForDoubled[1] == typedForDoubled[0] && typedForDoubled.drop(2).all { it.isLowerCase() }
        if ((!hasAutoCorrection || doubledCapitalOver) && isCorrectionEnabled) {
            val doubled = tastaDoubledLetter(wordComposer, typedForDoubled, suggestionsContainer)?.takeIf { d ->
                !doubledCapitalOver || suggestionsContainer.firstOrNull()?.let { c ->
                    !c.word.equals(d.word, ignoreCase = true) && tastaAnyFrequency(d.word) >= tastaAnyFrequency(c.word) } == true }
            if (doubled != null) {
                suggestionsContainer.removeAll { it.word.equals(doubled.word, ignoreCase = true) }
                suggestionsContainer.add(0, doubled)
                hasAutoCorrection = true
            }
        }
        tastaLap = TastaPerf.lap("s06", tastaLap)
        trace("s06")
        // Tasta: an unknown word two slips away from a common one the decoder didn't find (hsould -> should)
        if (!hasAutoCorrection && isCorrectionEnabled && !resultsArePredictions) {
            val slipped = tastaTwoSlips(wordComposer, capitalizedTypedWord.dropLast(trailingSingleQuotesCount), suggestionsContainer, ngramContext)
            if (slipped != null) {
                suggestionsContainer.removeAll { it.word.equals(slipped.word, ignoreCase = true) }
                suggestionsContainer.add(0, slipped)
                hasAutoCorrection = true
            }
        }
        tastaLap = TastaPerf.lap("s07", tastaLap)
        trace("s07")
        // Tasta: known words joined by a hyphen stay joined by it (hard-working: not hardworking)
        if (typedHyphen && hasAutoCorrection && suggestionsContainer.firstOrNull()?.word?.contains('-') == false
                && tastaJoinsWords(typedWordString)) hasAutoCorrection = false
        // Tasta: a hyphenated word with a slip in one part (gpod-looking -> good-looking)
        if (!hasAutoCorrection && isCorrectionEnabled && !resultsArePredictions) {
            val fixedParts = tastaHyphenParts(wordComposer, capitalizedTypedWord.dropLast(trailingSingleQuotesCount), suggestionsContainer,
                if (ngramContext.isNthPrevWordBeginningOfSentence(1)) null else ngramContext.getNthPrevWord(1)?.toString()?.takeIf { it.isNotEmpty() })
            if (fixedParts != null) {
                suggestionsContainer.removeAll { it.word.equals(fixedParts.word, ignoreCase = true) }
                suggestionsContainer.add(0, fixedParts)
                hasAutoCorrection = true
            }
        }
        tastaLap = TastaPerf.lap("s08", tastaLap)
        trace("s08")
        // Tasta: an unknown word with one clear candidate, every other one far behind; after the other rules (astaim: two slips -> știam) (svimba -> schimba, exfrsie -> excursie)
        if (!hasAutoCorrection && isCorrectionEnabled && allowsToBeAutoCorrected && !resultsArePredictions) {
            val sole = tastaSoleCandidate(wordComposer, capitalizedTypedWord.dropLast(trailingSingleQuotesCount), suggestionsContainer, ngramContext)
            if (sole >= 0) {
                suggestionsContainer.add(0, suggestionsContainer.removeAt(sole))
                hasAutoCorrection = true
            }
        }
        tastaLap = TastaPerf.lap("s09", tastaLap)
        trace("s09")
        // Tasta: a dictionary word almost nobody writes, one slip from a very common one (Tocai -> Tocmai, vani -> bani, inul -> unul)
        if (!hasAutoCorrection && isCorrectionEnabled && !resultsArePredictions) {
            val rare = tastaRareValidWord(wordComposer, capitalizedTypedWord.dropLast(trailingSingleQuotesCount), suggestionsContainer, ngramContext)
            if (rare >= 0) {
                suggestionsContainer.add(0, suggestionsContainer.removeAt(rare))
                hasAutoCorrection = true
            }
        }
        tastaLap = TastaPerf.lap("s10", tastaLap)
        trace("s10")
        // Tasta: letters typed in the wrong order (aswmoe -> awesome, foaert -> foarte): the most common word with the same letters
        if (isCorrectionEnabled && !resultsArePredictions && suggestionsContainer.isNotEmpty()) {
            val typedNow = capitalizedTypedWord.dropLast(trailingSingleQuotesCount)
            // no correction yet: the decoder's first word still counts when it is one slip away (cean: clean, not cane)
            val first = suggestionsContainer[0]
            // (lowercase only: a capital is a name more often, Eagdr -> Edgar, Romiana -> România)
            val nearFirst = !hasAutoCorrection && TastaTune.anagramNearFirst && typedNow.none { it.isUpperCase() }
                && first.sourceDict.mDictType == Dictionary.TYPE_MAIN
                && !first.word.equals(typedNow, ignoreCase = true) && first.word.all { it.isLetter() }
                && TastaText.nearMissDistance(typedNow, first.word) <= 1
            val anagram = tastaAnagramOrLost(wordComposer, typedNow, if (hasAutoCorrection || nearFirst) first.word else null)
            val pick = if (anagram !== ANAGRAM_LOST) anagram
                else if (nearFirst && TastaTune.anagramNearFirstFix) first.word else null
            if (pick != null) {
                val i = suggestionsContainer.indexOfFirst { it.word == pick }
                val source = suggestionsContainer.firstOrNull { it.sourceDict.mDictType == Dictionary.TYPE_MAIN }?.sourceDict
                    ?: suggestionsContainer[0].sourceDict
                val info = if (i >= 0) suggestionsContainer.removeAt(i) else SuggestedWordInfo(pick, "", suggestionsContainer[0].score,
                    SuggestedWordInfo.KIND_CORRECTION, source, SuggestedWordInfo.NOT_AN_INDEX, SuggestedWordInfo.NOT_A_CONFIDENCE)
                suggestionsContainer.add(0, info)
                hasAutoCorrection = true
            }
        }
        tastaLap = TastaPerf.lap("s11", tastaLap)
        trace("s11")
        // Tasta: lowercase letters only capitalized into a rare name (aare -> Aare): a far more common word a slip away was meant (are)
        if (hasAutoCorrection && isCorrectionEnabled && !resultsArePredictions && TastaTune.rareNames) {
            val typedNow = capitalizedTypedWord.dropLast(trailingSingleQuotesCount)
            val current = suggestionsContainer.firstOrNull()
            if (current != null && typedNow.isNotEmpty() && typedNow.all { it.isLetter() } && typedNow.all { it.isLowerCase() }
                    && current.word != typedNow && current.word.equals(typedNow, ignoreCase = true)
                    && current.sourceDict.mDictType == Dictionary.TYPE_MAIN && !ExcludedWords.isKeptAsTyped(typedNow)) {
                val nameFrequency = mDictionaryFacilitator.getMainDictFrequency(current.word)
                val typedUnknown = mDictionaryFacilitator.getMainDictFrequency(typedNow) < 0
                val fix = (if (nameFrequency in 0..TastaTune.rareTypedMax && typedUnknown)
                    tastaRareFix(typedNow, nameFrequency, tastaSlipLanguages(suggestionsContainer)) else null)
                // 2-3 letters (wa -> Wa, ij -> Ij, zia -> Zia): the decoder's next common word (was, în, zis)
                ?: if (TastaTune.rareNamesShort && typedNow.length <= 3 && nameFrequency <= TastaTune.rareTypedMax && typedUnknown)
                    suggestionsContainer.drop(1).firstOrNull { s ->
                        s.sourceDict.mDictType == Dictionary.TYPE_MAIN && s.word.all { it.isLetter() && it.isLowerCase() }
                            && !s.word.equals(typedNow, ignoreCase = true) && kotlin.math.abs(s.word.length - typedNow.length) <= 1
                            && mDictionaryFacilitator.getMainDictFrequency(s.word) >= TastaTune.rareNamesShortFrequency
                    }?.word
                else null
                if (fix != null)
                    fix.let { word ->
                        val info = suggestionsContainer.firstOrNull { it.word == word } ?: SuggestedWordInfo(word, "", current.score,
                            SuggestedWordInfo.KIND_CORRECTION, current.sourceDict, SuggestedWordInfo.NOT_AN_INDEX, SuggestedWordInfo.NOT_A_CONFIDENCE)
                        suggestionsContainer.removeAll { it.word.equals(word, ignoreCase = true) }
                        suggestionsContainer.add(0, info)
                    }
            }
        }
        tastaLap = TastaPerf.lap("s12", tastaLap)
        trace("s12")
        // Tasta: two swapped letters are a common slip: a clearly more common swap fix wins over the correction (raelly -> really)
        if (hasAutoCorrection && isCorrectionEnabled && !resultsArePredictions && TastaTune.swapOverDecoder) {
            val swapped = tastaSwapOverCorrection(wordComposer, capitalizedTypedWord.dropLast(trailingSingleQuotesCount), suggestionsContainer)
            if (swapped != null) {
                suggestionsContainer.removeAll { it.word.equals(swapped.word, ignoreCase = true) }
                suggestionsContainer.add(0, swapped)
            }
        }
        // Tasta: an unknown capitalized word close to an English word that is always capitalized but is not a name
        // (Fnech -> French, Enfish -> English, Mnday -> Monday, not the name Mandy)
        if (isCorrectionEnabled && !resultsArePredictions && TastaTune.capitalWords) {
            val capital = tastaCapitalWord(wordComposer, capitalizedTypedWord.dropLast(trailingSingleQuotesCount), suggestionsContainer, hasAutoCorrection)
            if (capital != null) {
                suggestionsContainer.removeAll { it.word == capital.word }
                suggestionsContainer.add(0, capital)
                hasAutoCorrection = true
            }
        }
        // Tasta: words written together that never are (dece -> de ce, alot -> a lot)
        if (isCorrectionEnabled && !resultsArePredictions && TastaTune.splitTogether && wordComposer.isComposingWord && !wordComposer.isResumed
                && !wordComposer.isBatchMode && suggestionsContainer.isNotEmpty()) {
            val typedNow = capitalizedTypedWord.dropLast(trailingSingleQuotesCount)
            val words = if (ExcludedWords.isKeptAsTyped(typedNow)) null
                else TastaTogether.split(typedNow, mDictionaryFacilitator.languages)
            if (words != null) {
                val source = suggestionsContainer.firstOrNull { it.sourceDict.mDictType == Dictionary.TYPE_MAIN }?.sourceDict ?: suggestionsContainer[0].sourceDict
                val info = suggestionsContainer.firstOrNull { it.word == words } ?: SuggestedWordInfo(words, "", suggestionsContainer[0].score,
                    SuggestedWordInfo.KIND_CORRECTION, source, SuggestedWordInfo.NOT_AN_INDEX, SuggestedWordInfo.NOT_A_CONFIDENCE)
                suggestionsContainer.removeAll { it.word.equals(words, ignoreCase = true) }
                suggestionsContainer.add(0, info)
                hasAutoCorrection = true
            }
        }
        // Tasta: the capital landed on the second letter (aMry, oBil, iTneti): the first two letters were swapped,
        // and the capital belongs first (Mary, Boil, Țineți). Brand names typed that way stay (iPod: a dictionary word).
        if (isCorrectionEnabled && !resultsArePredictions && TastaTune.swappedCapital) {
            tastaSwappedCapital(wordComposer, capitalizedTypedWord.dropLast(trailingSingleQuotesCount), suggestionsContainer)?.let { fixed ->
                suggestionsContainer.removeAll { it.word == fixed.word }
                suggestionsContainer.add(0, fixed)
                hasAutoCorrection = true
            }
        }
        tastaLap = TastaPerf.lap("s13", tastaLap)
        trace("s13")
        // Tasta: a correction that only adds letters at the end (remembe -> remembered) gives way to a shorter word that
        // does the same with fewer letters and scores almost as well (remember): letters left out are rare
        if (hasAutoCorrection && isCorrectionEnabled && !resultsArePredictions && TastaTune.shorterCompletion) {
            val typedNow = TastaText.strip(capitalizedTypedWord.dropLast(trailingSingleQuotesCount).lowercase())
            val current = suggestionsContainer.firstOrNull()
            if (current != null && typedNow.length >= 4 && current.sourceDict.mDictType == Dictionary.TYPE_MAIN) {
                val currentKey = TastaText.strip(current.word.lowercase())
                if (currentKey.startsWith(typedNow) && currentKey.length - typedNow.length >= 2) {
                    val shorter = suggestionsContainer.filter { s ->
                        val k = TastaText.strip(s.word.lowercase())
                        s !== current && !s.isEmoji && s.sourceDict.mDictType == Dictionary.TYPE_MAIN && s.word.all { it.isLetter() }
                            && s.word[0].isUpperCase() == current.word[0].isUpperCase()
                            && k.startsWith(typedNow) && k.length > typedNow.length && k.length < currentKey.length
                            && s.score >= current.score * TastaTune.shorterCompletionScore
                    }.minByOrNull { it.word.length }
                    if (shorter != null) {
                        suggestionsContainer.remove(shorter)
                        suggestionsContainer.add(0, shorter)
                    }
                }
            }
        }
        // Tasta: after all rules, the correction gives way to another candidate that is clearly likelier when everything
        // counts at once (to cime: come, not cine; de incensu: incendiu, not incense)
        if (hasAutoCorrection && isCorrectionEnabled && !resultsArePredictions && TastaTune.channelRank) {
            val better = tastaBestCorrection(wordComposer, capitalizedTypedWord.dropLast(trailingSingleQuotesCount), suggestionsContainer, ngramContext)
            if (better > 0) suggestionsContainer.add(0, suggestionsContainer.removeAt(better))
        }
        // Tasta: a final a / ă typed as "a" by someone who does not type diacritics: the context picks (fața / față)
        if (isCorrectionEnabled && !resultsArePredictions) {
            tastaFinalA(wordComposer, capitalizedTypedWord.dropLast(trailingSingleQuotesCount), suggestionsContainer,
                hasAutoCorrection, ngramContext)?.let { hasAutoCorrection = it }
        }
        // Tasta: a known acronym in capitals is not the accented word with its letters (the USA: not UȘĂ); in a text all in
        // capitals (INCHIDE USA) it may be
        if (hasAutoCorrection && TastaTune.keepAcronyms && !resultsArePredictions) {
            val typedNow = capitalizedTypedWord.dropLast(trailingSingleQuotesCount)
            val previous = if (ngramContext.isNthPrevWordBeginningOfSentence(1)) null else ngramContext.getNthPrevWord(1)?.toString()
            if (typedNow.length <= 5 && typedNow.all { it.isLetter() } && TastaRank.isAcronym(typedNow)
                    && suggestionsContainer.firstOrNull()?.word?.let { TastaText.isDiacriticVariant(typedNow, it) } == true
                    && !(previous != null && TastaRank.isAcronym(previous))
                    && mDictionaryFacilitator.getExactFrequencyByLanguage(typedNow).isNotEmpty()) hasAutoCorrection = false
        }
        tastaLap = TastaPerf.lap("s14", tastaLap)
        trace("s14")
        // Tasta: while a word is being typed, show the common words it is the start of (bir -> birou), not only
        // look-alikes of the same length (bit, bid)
        if (!resultsArePredictions && isCorrectionEnabled)
            tastaPromoteCompletions(wordComposer, capitalizedTypedWord.dropLast(trailingSingleQuotesCount), suggestionsContainer,
                hasAutoCorrection, ngramContext)
        tastaLap = TastaPerf.lap("s15a-completions", tastaLap)
        tastaDropOldSpellings(typedWordString, suggestionsContainer)
        tastaLap = TastaPerf.lap("s15b-oldspellings", tastaLap)
        val typedWordInfo = SuggestedWordInfo(typedWordString, "", SuggestedWordInfo.MAX_SCORE,
            SuggestedWordInfo.KIND_TYPED, typedWordFirstOccurrenceWordInfo?.sourceDict ?: Dictionary.DICTIONARY_USER_TYPED,
            SuggestedWordInfo.NOT_AN_INDEX , SuggestedWordInfo.NOT_A_CONFIDENCE)
        if (typedWordString.isNotEmpty()) {
            suggestionsContainer.add(0, typedWordInfo)
        }
        val suggestionsList = if (SuggestionStripView.DEBUG_SUGGESTIONS && suggestionsContainer.isNotEmpty())
                getSuggestionsInfoListWithDebugInfo(capitalizedTypedWord, suggestionsContainer)
            else suggestionsContainer

        val inputStyle = if (resultsArePredictions) {
            if (suggestionResults.ngramContext.isBeginningOfSentenceContext) InputStyle.BEGINNING_OF_SENTENCE_PREDICTION
            else InputStyle.PREDICTION
        } else {
            inputStyleIfNotPrediction
        }

        useDefaultEmojiSkinTone(suggestionsList)

        // If there is an incoming autocorrection, make sure typed word is shown, so user is able to override it.
        // Otherwise, if the relevant setting is enabled, show the typed word in the middle.
        val typedWordWasCapitalized = capitalizedTypedWord != typedWordString
        val correctToCapitalizedWord = typedWordWasCapitalized && isCorrectionEnabled && Settings.getValues().mAutoCorrectCapitalizedSuggestion
            && !wordComposer.isCursorFrontOrMiddleOfComposingWord && typedWordString.drop(1).none { it.isUpperCase() }
        val indexOfTypedWord = 1 + if (hasAutoCorrection) SuggestedWords.INDEX_OF_AUTO_CORRECTION else SuggestedWords.INDEX_OF_TYPED_WORD
        if (
            (hasAutoCorrection
                || (Settings.getValues().mCenterSuggestionTextToEnter && !wordComposer.isResumed)
                || typedWordWasCapitalized
            ) && suggestionsList.size >= indexOfTypedWord && capitalizedTypedWord.isNotEmpty()) {
            if (typedWordFirstOccurrenceWordInfo != null) {
                addDebugInfo(typedWordFirstOccurrenceWordInfo, capitalizedTypedWord)
                suggestionsList.add(indexOfTypedWord, typedWordFirstOccurrenceWordInfo)
            } else {
                suggestionsList.add(indexOfTypedWord,
                    SuggestedWordInfo(capitalizedTypedWord, "", 0, SuggestedWordInfo.KIND_TYPED,
                        Dictionary.DICTIONARY_USER_TYPED, SuggestedWordInfo.NOT_AN_INDEX, SuggestedWordInfo.NOT_A_CONFIDENCE)
                )
            }
        }
        val isTypedWordValid = firstOccurrenceOfTypedWordInSuggestions > -1 || (!resultsArePredictions && !allowsToBeAutoCorrected)
        TastaPerf.end("s15", tastaLap)
        return SuggestedWords(suggestionsList, suggestionResults.rawSuggestions, typedWordInfo,
            isTypedWordValid, hasAutoCorrection || correctToCapitalizedWord, false, inputStyle, sequenceNumber)
    }

    // returns [allowsToBeAutoCorrected, hasAutoCorrection]
    // public for testing
    // todo: now we can do better tests, maybe make it private again and test via getSuggestedWords (and simplify if possible)
    fun shouldBeAutoCorrected(
        trailingSingleQuotesCount: Int,
        typedWordString: String,
        firstSuggestionInContainer: SuggestedWordInfo?,
        getEmptyWordSuggestions: () -> Pair<SuggestedWordInfo?, SuggestedWordInfo?>,
        isCorrectionEnabled: Boolean,
        wordComposer: WordComposer,
        suggestionResults: SuggestionResults,
        firstOccurrenceOfTypedWordInSuggestions: Int,
        typedWordInfo: SuggestedWordInfo?,
        tastaFirst: Pair<String, Float>? = null,
        pairFrequency: (String) -> Int = { -1 },
        typedFitsOwnLanguage: (String, String) -> Boolean = { _, _ -> false }
    ): Pair<Boolean, Boolean> {
        val consideredWord = typedWordString.dropLast(trailingSingleQuotesCount)
        val firstAndTypedEmptyInfos by lazy { getEmptyWordSuggestions() }
        // Tasta: a very rare typed word next to a much more common correction (taht -> that) counts as a typo
        // (only words from the main dictionaries: the user's own words, contacts and history are never weak)
        val weakTyped = typedWordInfo != null && typedWordInfo.sourceDict.mDictType == Dictionary.TYPE_MAIN
            && firstSuggestionInContainer != null && consideredWord.length > 1
            && !firstSuggestionInContainer.word.equals(consideredWord, ignoreCase = true)
            && !TastaText.isSpellingVariant(consideredWord, firstSuggestionInContainer.word)
            && run {
                val lower = consideredWord.lowercase()
                val typedFreq = maxOf(mDictionaryFacilitator.getMainDictFrequency(lower),
                    mDictionaryFacilitator.getMainDictFrequency(lower.replaceFirstChar { it.uppercaseChar() }))
                val firstFreq = mDictionaryFacilitator.getMainDictFrequency(firstSuggestionInContainer.word.lowercase())
                // rare real words (bated, where's) stay: only two swapped letters (taht) or a far more common word (fof -> off)
                val margin = if (TastaRank.isTransposition(consideredWord, firstSuggestionInContainer.word)) TastaRank.WEAK_WORD_MARGIN
                    else TastaRank.WEAK_WORD_FAR_MARGIN
                typedFreq < TastaRank.WEAK_WORD_FREQUENCY && firstFreq >= typedFreq.coerceAtLeast(0) + margin
                    && consideredWord.none { it == '\'' || it == '\u2019' } && !ExcludedWords.isKeptAsTyped(consideredWord)
            }

        val scoreLimit = Settings.getValues().mScoreLimitForAutocorrect
        // We allow auto-correction if whitelisting is not required or the word is whitelisted,
        // or if the word had more than one char and was not suggested.
        val allowsToBeAutoCorrected: Boolean
        if (SHOULD_AUTO_CORRECT_USING_NON_WHITE_LISTED_SUGGESTION || weakTyped
                || firstSuggestionInContainer?.isKindOf(SuggestedWordInfo.KIND_WHITELIST) == true
                || (consideredWord.length > 1
                    && typedWordInfo?.sourceDict == null // more than 1 letter and not in dictionary
                    // if the typed word contains @ or ., the suggestion also needs to contain it
                    // (avoid autocorrecting mail addresses, URLs & similar to something different)
                    && (!typedWordString.contains('@') || firstSuggestionInContainer?.word?.contains('@') == true)
                    && (!typedWordString.contains('.') || firstSuggestionInContainer?.word?.contains('.') == true)
                    )
            ) {
            allowsToBeAutoCorrected = true
        } else if (firstSuggestionInContainer != null && typedWordString.isNotEmpty()) {
            // maybe allow autocorrect, depending on scores and emptyWordSuggestions
            val first = firstAndTypedEmptyInfos.first
            val typed = firstAndTypedEmptyInfos.second
            allowsToBeAutoCorrected = when {
                firstSuggestionInContainer.score > scoreLimit -> true // suggestion has good score, allow
                first == null -> false // no autocorrect if first suggestion unknown in this ngram context
                typed == null -> true // allow autocorrect if typed word not known in this ngram context, todo: this may be too aggressive
                else -> first.score - typed.score > 20 // autocorrect if suggested word has clearly higher score for empty word suggestions
            }
        } else {
            allowsToBeAutoCorrected = false
        }
        // Tasta: the user undid an autocorrection of this word often enough: leave it alone
        if (consideredWord.isNotEmpty() && ExcludedWords.isKeptAsTyped(consideredWord)) return false to false
        // Tasta: no capitals the user did not type: never an acronym (cnd -> CND, It -> IT), and a real word
        // is not capitalized into a name (you -> You, be -> Be). i -> I is a whitelist entry and stays.
        if (firstSuggestionInContainer != null && consideredWord.length > 1
                && !firstSuggestionInContainer.isKindOf(SuggestedWordInfo.KIND_WHITELIST)) {
            val w = firstSuggestionInContainer.word
            if (TastaRank.isAcronym(w) && !TastaRank.isAcronym(consideredWord) && !wordComposer.isAllUpperCase) return false to false
            val typedIsReal = typedWordInfo != null && typedWordInfo.sourceDict.mDictType != Dictionary.TYPE_USER_TYPED
            if (typedIsReal && w != consideredWord && w.equals(consideredWord, ignoreCase = true)) return false to false
        }
        // Tasta: a word capitalized by hand in the middle of a sentence (a name: Hans, Sami) is not respelled
        // into another word with diacritics (Hâns, Să-mi); real typo fixes still happen
        if (firstSuggestionInContainer != null && consideredWord.isNotEmpty() && consideredWord[0].isUpperCase()
                && !wordComposer.wasAutoCapitalized() && typedWordInfo == null
                && TastaText.isSpellingVariant(consideredWord, firstSuggestionInContainer.word)
                && !consideredWord.equals(firstSuggestionInContainer.word, ignoreCase = true)
                // a name the dictionary itself writes with a capital is meant (Franta -> Franța, Romania -> România)
                && !(TastaTune.properNounRespelling && isProperNoun(firstSuggestionInContainer.word)))
            return false to false
        // Tasta: keep what the user typed when it is a real word (or a single letter, like Romanian "e" = "este").
        // Only respelling the same word is still allowed (sa -> să, i -> I, ill -> I'll), if the checks below agree.
        if (Settings.getValues().mKeepValidWords && firstSuggestionInContainer != null && consideredWord.isNotEmpty()) {
            val typedIsValid = typedWordInfo != null && typedWordInfo.sourceDict.mDictType != Dictionary.TYPE_USER_TYPED && !weakTyped
            val singleLetter = consideredWord.codePointCount(0, consideredWord.length) == 1
            if ((typedIsValid || singleLetter) && !TastaText.isSpellingVariant(consideredWord, firstSuggestionInContainer.word))
                return false to false
            // Tasta: typed without diacritics and the version with diacritics is clearly more common
            // (sa -> să, si -> și, in -> în), but not when both are common (ca / că)
            if (typedIsValid && TastaText.isDiacriticVariant(consideredWord, firstSuggestionInContainer.word)) {
                // Both are real words (familia sa / să vină, rusa / rusă). The previous word decides: what it
                // predicts (word pairs) wins. Without such evidence, a word that only differs in a final a/ă
                // (Romanian article: casa = the house, casă = a house) is not changed for someone who types
                // diacritics: their "a" was meant. Someone who never types them gets the more common form.
                // a word of the other language (green tea) is not respelled into a look-alike (te-a) that the
                // previous word predicts less
                if (typedFitsOwnLanguage(consideredWord, firstSuggestionInContainer.word)) return false to false
                val ctxVariant = firstAndTypedEmptyInfos.first
                val ctxTyped = firstAndTypedEmptyInfos.second
                // word pairs looked up directly (they also hold rare pairs that tell look-alikes apart: nu s-a);
                // the prediction list is the fallback
                val pairVariant = pairFrequency(firstSuggestionInContainer.word)
                val pairTyped = pairFrequency(consideredWord)
                val contextPrefersTyped = if (pairVariant >= 0 || pairTyped >= 0) pairTyped >= 0 && pairTyped >= pairVariant
                    else ctxTyped != null && (ctxVariant == null || ctxTyped.score >= ctxVariant.score)
                val contextPrefersVariant = if (pairVariant >= 0 || pairTyped >= 0) pairVariant > pairTyped
                    else ctxVariant != null && (ctxTyped == null || ctxVariant.score > ctxTyped.score)
                if (contextPrefersTyped) return false to false
                if (!contextPrefersVariant && typesDiacritics() && TastaText.differsOnlyInFinalA(consideredWord, firstSuggestionInContainer.word))
                    return false to false
                // typed without diacritics and the version with diacritics is clearly more common
                // (sa -> să, si -> și, in -> în), but not when both are common (ca / că)
                if (isCorrectionEnabled && wordComposer.isComposingWord && !wordComposer.isResumed
                        && !wordComposer.hasDigits() && TastaText.strip(consideredWord) == consideredWord.lowercase()) {
                    if (contextPrefersVariant) return true to true
                    // "in": în in a Romanian sentence, in in an English one
                    val typedFreq = mDictionaryFacilitator.getFrequencyInTypedLanguage(consideredWord.lowercase())
                    val variantFreq = mDictionaryFacilitator.getMainDictFrequency(firstSuggestionInContainer.word.lowercase())
                    // a common word in the other language only gives way to a common variant:
                    // in -> în, but not is -> îs, has -> hâș, out -> ouț, I -> Î
                    val anyFreq = maxOf(mDictionaryFacilitator.getMainDictFrequency(consideredWord.lowercase()),
                        mDictionaryFacilitator.getMainDictFrequency(consideredWord.lowercase().replaceFirstChar { it.uppercaseChar() }))
                    if (variantFreq >= 0 && variantFreq - typedFreq.coerceAtLeast(0) >= DIACRITIC_FREQUENCY_MARGIN
                            && variantFreq >= anyFreq - DIACRITIC_FREQUENCY_MARGIN)
                        return true to true
                    // the dictionary keeps both spellings from texts typed without diacritics (hartuit 88 / hărțuit 92), but
                    // the subtitle counts tell them apart (0 / 128; rugam 1179 / rugăm 5942): for someone who never types
                    // diacritics, in a Romanian sentence, the far more counted one (not a common English word: in, as)
                    // (letters with diacritics only, no hyphen: ceai stays, not ce-ai)
                    if (TastaTune.diacriticCounts && !typesDiacritics() && '-' !in firstSuggestionInContainer.word
                            && firstSuggestionInContainer.word.length == consideredWord.length
                            && !TastaText.differsOnlyInFinalA(consideredWord, firstSuggestionInContainer.word)) {
                        val language = mDictionaryFacilitator.preferredLocale?.language
                        if (language != null && firstSuggestionInContainer.sourceDict.mLocale?.language == language
                                && TastaPairs.isReady(language)) {
                            val variantCount = TastaPairs.count(language, firstSuggestionInContainer.word.lowercase())
                            val typedCount = TastaPairs.count(language, consideredWord.lowercase())
                            val elsewhere = mDictionaryFacilitator.languages.filter { it != language && TastaPairs.isReady(it) }
                                .maxOfOrNull { TastaPairs.count(it, consideredWord.lowercase()) } ?: 0L
                            if (variantCount >= TastaTune.diacriticCountsMin && variantCount >= TastaTune.diacriticCountsRatio * maxOf(typedCount, 1L)
                                    && elsewhere < TastaTune.diacriticCountsOtherMax)
                                return true to true
                        }
                    }
                }
                return false to false
            }
        }
        // If correction is not enabled, we never auto-correct. This is for example for when
        // the setting "Auto-correction" is "off": we still suggest, but we don't auto-correct.
        val hasAutoCorrection: Boolean
        if (!isCorrectionEnabled
            || !allowsToBeAutoCorrected // If the word does not allow to be auto-corrected, then we don't auto-correct.
            || !wordComposer.isComposingWord // If we are doing prediction, then we never auto-correct of course
            || suggestionResults.isEmpty() // If we don't have suggestion results, we can't evaluate the first suggestion for auto-correction
            || wordComposer.hasDigits() // If the word has digits, we never auto-correct because it's likely the word was type with a lot of care // todo: but what if user touched the number row?
            || (wordComposer.isMostlyCaps && !wordComposer.isAllUpperCase) // If the word is mostly caps, we never auto-correct because this is almost certainly intentional
            || wordComposer.isResumed // We never auto-correct when suggestions are resumed because it would be unexpected
            // If we don't have a main dictionary, we never want to auto-correct. The reason
            // for this is, the user may have a contact whose name happens to match a valid
            // word in their language, and it will unexpectedly auto-correct. For example, if
            // the user types in English with no dictionary and has a "Will" in their contact
            // list, "will" would always auto-correct to "Will" which is unwanted. Hence, no
            // main dict => no auto-correct. Also, it would probably get obnoxious quickly.
            // TODO: now that we have personalization, we may want to re-evaluate this decision
            || !mDictionaryFacilitator.hasAtLeastOneInitializedMainDictionary()
        ) {
            hasAutoCorrection = false
        } else {
            val firstSuggestion = firstSuggestionInContainer ?: suggestionResults.first()
            if (suggestionResults.firstSuggestionExceedsConfidenceThreshold && firstOccurrenceOfTypedWordInSuggestions != 0) {
                // mFirstSuggestionExceedsConfidenceThreshold is always set to false, so currently this branch is useless
                return true to true
            }
            // Tasta: the re-ranked score (see TastaRank) decides when it was computed for this suggestion
            val exceedsThreshold = if (tastaFirst != null && tastaFirst.first == firstSuggestion.word)
                    firstSuggestion.isKindOf(SuggestedWordInfo.KIND_WHITELIST) || (firstSuggestion.isAppropriateForAutoCorrection
                        && tastaFirst.second >= mAutoCorrectionThreshold *
                            (if (consideredWord.first().isUpperCase() && !wordComposer.wasAutoCapitalized()) TastaRank.NAME_THRESHOLD_FACTOR else 1f))
                else AutoCorrectionUtils.suggestionExceedsThreshold(firstSuggestion, consideredWord, mAutoCorrectionThreshold)
            if (!exceedsThreshold) {
                // Score is too low for autocorrect
                // todo: maybe also do something here depending on ngram context?
                return true to false
            }
            // We have a high score, so we need to check if this suggestion is in the correct
            // form to allow auto-correcting to it in this language. For details of how this
            // is determined, see #isAllowedByAutoCorrectionWithSpaceFilter.
            val allowed = isAllowedByAutoCorrectionWithSpaceFilter(firstSuggestion)
            if (allowed && typedWordInfo != null && !weakTyped && typedWordInfo.score > scoreLimit) {
                // typed word is valid and has good score
                // do not auto-correct if typed word is better match than first suggestion
                val dictLocale = mDictionaryFacilitator.currentLocale
                if (firstSuggestion.score < scoreLimit) {
                    // don't allow if suggestion has too low score
                    return true to false
                }
                if (firstSuggestion.sourceDict.mLocale !== typedWordInfo.sourceDict.mLocale) {
                    // Tasta: a fixed replacement from the other language that tastaRerank let through (im -> I'm)
                    if (firstSuggestion.isKindOf(SuggestedWordInfo.KIND_WHITELIST) && tastaFirst?.first == firstSuggestion.word)
                        return true to true
                    // dict locale different -> return the better match
                    return true to (dictLocale == firstSuggestion.sourceDict.mLocale)
                }
                // the score difference may need tuning, but so far it seems alright
                val firstWordBonusScore =
                    ((if (firstSuggestion.isKindOf(SuggestedWordInfo.KIND_WHITELIST)) 20 else 0) // large bonus because it's wanted by dictionary
                            + (if (StringUtils.isLowerCaseAscii(typedWordString)) 5 else 0) // small bonus because typically only lower case ascii is typed (applies to latin keyboards only)
                            + if (firstSuggestion.score > typedWordInfo.score) 5 else 0) // small bonus if score is higher
                val firstScoreForEmpty = firstAndTypedEmptyInfos.first?.score ?: 0
                val typedScoreForEmpty = firstAndTypedEmptyInfos.second?.score ?: 0
                if (firstScoreForEmpty + firstWordBonusScore >= typedScoreForEmpty + 20) {
                    // first word is clearly better match for this ngram context
                    return true to true
                }
                hasAutoCorrection = false
            } else {
                hasAutoCorrection = allowed
            }
        }
        return allowsToBeAutoCorrected to hasAutoCorrection
    }

    /** Tasta: how often [word] follows the previous word (word pair entry in the language being typed), -1 if never */
    private val pairTargets = object : LinkedHashMap<String, List<String>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<String>>?) = size > 8
    }

    /** the words stored as following [prev] in [language]; recent answers kept (the same word is asked on every letter) */
    private fun tastaPairTargets(language: String, prev: String): List<String> =
        pairTargets.getOrPut("$language\u0000$prev") { mDictionaryFacilitator.getPairTargetsInLanguage(language, prev) }

    /**
     * Tasta: at the start of a sentence the dictionaries predict nothing (no sentence-start pairs). The words lines
     * start with most often in subtitles (out/loop-scripts/dictscripts/count_starts.py, 10 M lines per language) are
     * offered in the language being typed.
     */
    private fun tastaSentenceStartPredictions(ngramContext: NgramContext, suggestions: ArrayList<SuggestedWordInfo>) {
        if (!TastaTune.sentenceStartPredictions || suggestions.any { !it.isEmoji }) return
        if (!ngramContext.isNthPrevWordBeginningOfSentence(1)) return
        val language = mDictionaryFacilitator.preferredLocale?.language ?: mDictionaryFacilitator.mainLocale.language
        // with several languages, the likeliest starts of all of them: a word of another language loses as much as this person
        // rarely switches language between sentences (TastaStarts), so someone who keeps switching sees both (I, Nu, You)
        val languages = if (TastaTune.startStripAllLanguages) mDictionaryFacilitator.languages + language else listOf(language)
        TastaStarts.atStart(mDictionaryFacilitator.preferredLocale?.language)
        val penalty = TastaStarts.otherLanguagePenalty()
        val words = languages.distinct().flatMap { l ->
            SENTENCE_STARTS[l].orEmpty().map { (w, share) -> w to kotlin.math.ln(share) - if (l == language) 0.0 else penalty }
        }.sortedByDescending { it.second }.map { it.first }.distinctBy { it.lowercase() }.take(3)
        if (words.isEmpty()) return
        suggestions.addAll(0, words.map { SuggestedWordInfo(it, "", 0, SuggestedWordInfo.KIND_PREDICTION, Dictionary.DICTIONARY_HARDCODED,
            SuggestedWordInfo.NOT_AN_INDEX, SuggestedWordInfo.NOT_A_CONFIDENCE) })
    }

    /**
     * Tasta: after a name the dictionary does not know (Layla, Yanni) nothing is predicted. Names are followed by the
     * same few words in any text (Tom and / is / was; Maria nu / și / a), pooled offline from the pair counts of 20
     * common names per language, so those are offered in the language of the word before the name, or the one
     * being typed.
     */
    private fun tastaPredictionsAfterName(ngramContext: NgramContext, suggestions: ArrayList<SuggestedWordInfo>) {
        if (!TastaTune.predictionsAfterName || suggestions.any { !it.isEmoji }) return
        if (ngramContext.isNthPrevWordBeginningOfSentence(1)) return
        val last = ngramContext.getNthPrevWord(1)?.toString() ?: return
        if (last.length < 2 || !last[0].isUpperCase() || !last.all { it.isLetter() }) return
        if (mDictionaryFacilitator.getFrequencyByLanguage(last).isNotEmpty()
                || mDictionaryFacilitator.getFrequencyByLanguage(last.lowercase()).isNotEmpty()) return
        val before = if (ngramContext.isNthPrevWordBeginningOfSentence(2)) null else ngramContext.getNthPrevWord(2)?.toString()
        val languages = mDictionaryFacilitator.getFrequencyByLanguage("a").keys + mDictionaryFacilitator.mainLocale.language
        val language = mDictionaryFacilitator.preferredLocale?.language
            ?: before?.takeIf { it.isNotEmpty() }?.let { TastaPairs.mainLanguage(languages, it.lowercase()) }
            ?: mDictionaryFacilitator.mainLocale.language
        val words = AFTER_NAME[language] ?: return
        suggestions.addAll(0, words.map { SuggestedWordInfo(it, "", 0, SuggestedWordInfo.KIND_PREDICTION, Dictionary.DICTIONARY_HARDCODED,
            SuggestedWordInfo.NOT_AN_INDEX, SuggestedWordInfo.NOT_A_CONFIDENCE) })
    }

    /**
     * Tasta: subtitles split at apostrophes left pieces of English words in the word lists (we -> re, ll; I -> m;
     * why -> don). A piece that joins the last word into a word (we're, I'm) is not offered; one that is the start
     * of a word ending in 't is offered whole (don -> don't). Single letters other than the real one-letter words
     * (a, o, e, i, I) are not offered either.
     */
    private fun tastaPredictionFragments(ngramContext: NgramContext, suggestions: ArrayList<SuggestedWordInfo>) {
        if (!TastaTune.predictionFragments || suggestions.isEmpty()) return
        val last = if (ngramContext.isNthPrevWordBeginningOfSentence(1)) null
            else ngramContext.getNthPrevWord(1)?.toString()?.takeIf { it.isNotEmpty() }
        fun known(w: String) = mDictionaryFacilitator.getFrequencyByLanguage(w).isNotEmpty()
                || mDictionaryFacilitator.getFrequencyByLanguage(w.lowercase()).isNotEmpty()
        val seen = HashSet<String>()
        val out = ArrayList<SuggestedWordInfo>(suggestions.size)
        for (s in suggestions) {
            if (s.isEmoji) { out.add(s); continue }
            val w = s.word
            if (w.length == 1 && w != "I" && w.lowercase() !in ONE_LETTER_WORDS) continue
            if (last != null && w.length <= 3 && w.all { it.isLetter() } && known("$last'$w")) continue
            val whole = "$w't"
            val replaced = if (w.length in 2..6 && w.all { it.isLetter() } && known(whole)
                    && (mDictionaryFacilitator.getFrequencyByLanguage(w.lowercase()).values.maxOrNull() ?: -1) < TastaTune.predictionFragmentMax)
                s.copy(word = whole) else s
            if (seen.add(replaced.word.lowercase())) out.add(replaced)
        }
        if (out.size != suggestions.size || out.indices.any { out[it] !== suggestions[it] }) {
            suggestions.clear(); suggestions.addAll(out)
        }
    }

    /**
     * Tasta: next-word predictions in the language of the last word. Each language's word-pair counts tell how likely
     * the last word is there after the one before it (este, nu: Romanian; "I am": English). When one language is
     * clearly likelier, its predictions go first and the other language's most common words (the, to, of) after them;
     * if it has fewer than 3 among them, its most common next words from the pair table are added.
     */
    private fun tastaPredictionLanguage(ngramContext: NgramContext, suggestions: ArrayList<SuggestedWordInfo>) {
        if (!TastaTune.predictionLanguage || suggestions.isEmpty() || ngramContext.isNthPrevWordBeginningOfSentence(1)) return
        val last = ngramContext.getNthPrevWord(1)?.toString()?.lowercase() ?: return
        if (last.isEmpty() || !last.all { it.isLetter() || it == '-' || it == '\'' }) return
        val before = if (ngramContext.isNthPrevWordBeginningOfSentence(2)) null
            else ngramContext.getNthPrevWord(2)?.toString()?.takeIf { it.isNotEmpty() && it.all { c -> c.isLetter() || c == '-' || c == '\'' } }
        val languages = LinkedHashSet<String>()
        mDictionaryFacilitator.preferredLocale?.let { languages.add(it.language) }
        languages.add(mDictionaryFacilitator.mainLocale.language)
        suggestions.forEach { s -> s.sourceDict.mLocale?.let { if (s.sourceDict.mDictType == Dictionary.TYPE_MAIN) languages.add(it.language) } }
        // every enabled language: after a Romanian sentence the decoder may list no English word (I -> am, don't, was)
        if (TastaTune.predictionAllLanguages) languages.addAll(mDictionaryFacilitator.languages)
        if (languages.size < 2) return
        languages.forEach { TastaPairs.prepare(it) }
        if (!languages.all { TastaPairs.isReady(it) }) return
        // the two words together, P(before) P(last | before): a language that never saw "before" is not judged by
        // "last" alone (would you like: English); the language being typed now gets a small head start (Am I ...)
        val preferred = mDictionaryFacilitator.preferredLocale?.language
        val scores = languages.associateWith { l ->
            val pair = TastaPairs.logProbability(l, before, last) ?: return
            val first = if (before == null) 0.0 else TastaPairs.logProbability(l, null, before) ?: return
            pair + first + if (l == preferred) TastaTune.predictionLanguagePrior else 0f
        }
        val best = scores.maxByOrNull { it.value }?.key ?: return
        if (scores.any { it.key != best && scores.getValue(best) - it.value < TastaTune.predictionLanguageMargin }) return
        val targets = TastaPairs.line(best, last)?.top(12)?.map { it.first } ?: emptyList()
        val targetSet = targets.toHashSet()
        fun ofBest(s: SuggestedWordInfo) = !s.isEmoji && (s.sourceDict.mLocale?.language == best || s.word.lowercase() in targetSet)
        val front = ArrayList(suggestions.filter { ofBest(it) })
        if (front.size < 3) {
            val source = suggestions.firstOrNull { it.sourceDict.mDictType == Dictionary.TYPE_MAIN && it.sourceDict.mLocale?.language == best }?.sourceDict
                ?: suggestions.firstOrNull { it.sourceDict.mDictType == Dictionary.TYPE_MAIN }?.sourceDict ?: suggestions[0].sourceDict
            for (t in targets) {
                if (front.size >= 3) break
                if (front.any { it.word.equals(t, ignoreCase = true) }) continue
                if (t.length == 1 && t !in ONE_LETTER_WORDS) continue
                if (mDictionaryFacilitator.getFrequencyByLanguage(t)[best] == null) continue
                if (ExcludedWords.isExcluded(t)) continue
                val existing = suggestions.firstOrNull { !it.isEmoji && it.word.equals(t, ignoreCase = true) }
                front.add(existing ?: SuggestedWordInfo(t, "", 0, SuggestedWordInfo.KIND_PREDICTION, source,
                    SuggestedWordInfo.NOT_AN_INDEX, SuggestedWordInfo.NOT_A_CONFIDENCE))
            }
        }
        if (front.isEmpty()) return
        suggestions.removeAll(front.toSet())
        suggestions.addAll(0, front)
    }

    /**
     * Tasta: after two words, the words the last two predict (TastaNextWords) go first: "ce mai" -> faci, not "mult"
     * which "mai" alone predicts. The rest keep their order after them.
     */
    private fun tastaNextWordsAfterTwo(ngramContext: NgramContext, suggestions: ArrayList<SuggestedWordInfo>) {
        if (!TastaTune.nextWordsAfterTwo || suggestions.isEmpty()) return
        val last = ngramContext.getNthPrevWord(1)?.toString() ?: return
        val before = ngramContext.getNthPrevWord(2)?.toString() ?: return
        if (last.isEmpty() || before.isEmpty() || ngramContext.isNthPrevWordBeginningOfSentence(1)
                || ngramContext.isNthPrevWordBeginningOfSentence(2)) return
        val languages = LinkedHashSet<String>()
        mDictionaryFacilitator.preferredLocale?.let { languages.add(it.language) }
        languages.add(mDictionaryFacilitator.mainLocale.language)
        suggestions.forEach { s -> s.sourceDict.mLocale?.let { if (s.sourceDict.mDictType == Dictionary.TYPE_MAIN) languages.add(it.language) } }
        // every enabled language: after a Romanian sentence the decoder may list no English word (I -> am, don't, was)
        if (TastaTune.predictionAllLanguages) languages.addAll(mDictionaryFacilitator.languages)
        val best = HashMap<String, Pair<String, Int>>()
        languages.forEach { TastaNextWords.prepare(it); TastaPairs.prepare(it) }
        for ((w, score) in TastaNextWords.lookupOwn(languages, before, last)) {
            val k = w.lowercase()
            if (k.length == 1 && k !in ONE_LETTER_WORDS) continue // a piece of a word (avertizat pe: d)
            if (score > (best[k]?.second ?: -1)) best[k] = w to score
        }
        if (best.isEmpty()) return
        val source = suggestions.firstOrNull { it.sourceDict.mDictType == Dictionary.TYPE_MAIN }?.sourceDict ?: suggestions[0].sourceDict
        val front = best.values.sortedByDescending { it.second }.map { (w, _) ->
            suggestions.firstOrNull { !it.isEmoji && it.word.equals(w, ignoreCase = true) }
                ?: SuggestedWordInfo(w, "", 0, SuggestedWordInfo.KIND_PREDICTION, source,
                    SuggestedWordInfo.NOT_AN_INDEX, SuggestedWordInfo.NOT_A_CONFIDENCE)
        }
        suggestions.removeAll(front.toSet())
        suggestions.addAll(0, front)
    }

    /**
     * Tasta: a short word left as typed by someone who types no diacritics can be another word (va: va fi / vă rog). When the
     * other reading has a next word far more common than the third one shown, and the word before allows that reading (not
     * after "Tom": Tom va ...), it takes the third place. The word itself is corrected once the next word is typed.
     */
    private fun tastaNextWordOtherReading(ngramContext: NgramContext, suggestions: ArrayList<SuggestedWordInfo>) {
        if (!TastaTune.nextWordOtherReading || suggestions.size < 3 || suggestions.take(3).any { it.isEmoji } || typesDiacritics()
                || ngramContext.isNthPrevWordBeginningOfSentence(1)) return
        val last = ngramContext.getNthPrevWord(1)?.toString()?.lowercase() ?: return
        if (last.length !in 2..4 || !last.all { it in 'a'..'z' }) return
        val before = if (ngramContext.isNthPrevWordBeginningOfSentence(2)) null
            else ngramContext.getNthPrevWord(2)?.toString()?.takeIf { it.isNotEmpty() }
        val language = mDictionaryFacilitator.preferredLocale?.language ?: mDictionaryFacilitator.mainLocale.language
        if (!TastaPairs.isReady(language)) return
        val lastCount = TastaPairs.count(language, last)
        if (mDictionaryFacilitator.languages.any { it != language && TastaPairs.isReady(it) && TastaPairs.count(it, last) * 4 > lastCount }) return
        var readings = listOf("")
        for (c in last) readings = readings.flatMap { r -> (OTHER_READINGS[c] ?: c.toString()).map { r + it } }
        var word: String? = null
        var count = 0L
        for (reading in readings) {
            if (reading == last) continue
            val total = TastaPairs.count(language, reading)
            if (total < TastaTune.nextWordOtherReadingMin) continue
            if (before != null && TastaPairs.pairCount(language, before, reading) < TastaPairs.pairCount(language, before, last)) continue
            for ((w, n) in TastaPairs.line(language, reading)?.top(3) ?: continue) {
                if (n < TastaTune.nextWordOtherReadingMin || n.toLong() * 10 < total || n <= count) continue
                if (suggestions.take(3).any { it.word.equals(w, ignoreCase = true) } || ExcludedWords.isExcluded(w)) continue
                word = w; count = n.toLong()
            }
        }
        if (word == null || count < 3 * maxOf(TastaPairs.pairCount(language, last, suggestions[2].word), 1L)) return
        val source = suggestions.firstOrNull { it.sourceDict.mDictType == Dictionary.TYPE_MAIN && it.sourceDict.mLocale?.language == language }?.sourceDict
            ?: suggestions[0].sourceDict
        val listed = suggestions.indexOfFirst { !it.isEmoji && it.word.equals(word, ignoreCase = true) }
        suggestions.add(2, if (listed >= 0) suggestions.removeAt(listed) else SuggestedWordInfo(word, "", 0,
            SuggestedWordInfo.KIND_PREDICTION, source, SuggestedWordInfo.NOT_AN_INDEX, SuggestedWordInfo.NOT_A_CONFIDENCE))
    }

    private fun tastaPairFrequency(ngramContext: NgramContext, word: String): Int {
        val prev = ngramContext.getNthPrevWord(1)?.toString() ?: return -1
        if (ngramContext.isNthPrevWordBeginningOfSentence(1) || prev.isEmpty()) return -1
        // word pairs are stored in lowercase; the previous word may be capitalized at the start of a sentence
        val lower = NgramContext(NgramContext.WordInfo(prev.lowercase()))
        return maxOf(mDictionaryFacilitator.getNgramFrequencyInTypedLanguage(ngramContext, word.lowercase()),
            mDictionaryFacilitator.getNgramFrequencyInTypedLanguage(lower, word.lowercase()))
    }

    /**
     * Tasta: [typed] is a word only in languages where [variant] is not (tea: English, te-a: Romanian), and the
     * previous word was followed by it there more often than by [variant] in its own languages (green tea).
     */
    private fun tastaTypedFitsOwnLanguage(typed: String, variant: String, ngramContext: NgramContext): Boolean {
        if (!TastaTune.ownLanguageTyped || ngramContext.isNthPrevWordBeginningOfSentence(1)) return false
        val previous = ngramContext.getNthPrevWord(1)?.toString()?.takeIf { p -> p.isNotEmpty() && p.all { it.isLetter() || it == '-' || it == '\'' } }
            ?: return false
        val typedLanguages = mDictionaryFacilitator.getFrequencyByLanguage(typed.lowercase()).keys
        val variantLanguages = mDictionaryFacilitator.getFrequencyByLanguage(variant.lowercase()).keys
        val own = typedLanguages - variantLanguages
        if (own.isEmpty() || variantLanguages.isEmpty()) return false
        (own + variantLanguages).forEach { TastaPairs.prepare(it) }
        if ((own + variantLanguages).any { !TastaPairs.isReady(it) }) return false
        val typedPair = own.maxOf { TastaPairs.pairCount(it, previous, typed) }
        val variantPair = variantLanguages.maxOf { TastaPairs.pairCount(it, previous, variant) }
        if (typedPair >= TastaTune.ownLanguageTypedMin && typedPair > variantPair) return true
        // the pair tables keep only each word's most common followers: the dictionaries' own word pairs too
        if (variantPair > 0) return false
        val prev = previous.lowercase()
        val dictTyped = own.maxOf { mDictionaryFacilitator.getNgramFrequencyInLanguage(it, prev, typed.lowercase()) }
        val dictVariant = variantLanguages.maxOf { mDictionaryFacilitator.getNgramFrequencyInLanguage(it, prev, variant.lowercase()) }
        if (dictTyped >= 0 && dictVariant < 0) return true
        // the keyboard is sure the text is in a language that has only the typed word, and the previous word is
        // one of its words too (green tea: English, where te-a does not exist)
        val preferred = mDictionaryFacilitator.preferredLocale?.language ?: return false
        return TastaTune.ownLanguagePrevious && preferred in own
            && preferred in mDictionaryFacilitator.getFrequencyByLanguage(prev).keys
    }

    /**
     * Tasta: when [suggestions] hold two or more respellings of [typed] (diacritics or hyphens: sa -> să / s-a),
     * moves the one the previous word predicts most strongly to the front. Returns true if it moved one.
     */
    private fun tastaPickRespellingByContext(wordComposer: WordComposer, typed: String, suggestions: ArrayList<SuggestedWordInfo>,
            ngramContext: NgramContext): Boolean {
        if (!wordComposer.isComposingWord || wordComposer.isResumed || wordComposer.isBatchMode || typed.isEmpty()) return false
        val first = suggestions.firstOrNull() ?: return false
        if (!TastaText.isDiacriticVariant(typed, first.word)) return false
        val variants = suggestions.filter { !it.isEmoji && TastaText.isDiacriticVariant(typed, it.word) }
        if (variants.size < 2) return false
        fun ctxScore(w: String) = tastaPairFrequency(ngramContext, w)
        val best = variants.maxByOrNull { ctxScore(it.word) } ?: return false
        if (best === first || ctxScore(best.word) <= ctxScore(first.word)) return false
        suggestions.remove(best)
        suggestions.add(0, best)
        return true
    }

    /**
     * Tasta: moves the best correction (by [TastaRank.score]) to the front of [suggestions].
     * Returns that word and its score, or null if nothing was ranked.
     */
    private fun tastaRerank(wordComposer: WordComposer, typed: String, suggestions: ArrayList<SuggestedWordInfo>,
            ngramContext: NgramContext): Pair<String, Float>? {
        if (!wordComposer.isComposingWord || wordComposer.isResumed || wordComposer.isBatchMode || typed.length < 2) return null
        val first = suggestions.firstOrNull() ?: return null
        if (first.isKindOf(SuggestedWordInfo.KIND_SHORTCUT) && !first.isEmoji) return null // the user's own text shortcut
        var bestIndex = -1
        var best = Float.NEGATIVE_INFINITY
        var firstIndex = -1
        var firstScore = 0f
        var ruleApplied = false
        var ranked = 0
        // typed in lowercase, without shift: capitals in a candidate come from the dictionary, not from the user
        val plainLowercase = typed.none { it.isUpperCase() } && !wordComposer.wasShiftedNoLock() && !wordComposer.isAllUpperCase
        // two languages: a fixed replacement from the other language (il -> I'll) gives way when the language
        // being typed has its own spelling of the same word (îl); without one (im) it applies (I'm)
        val preferredLanguage = (mDictionaryFacilitator.preferredLocale ?: mDictionaryFacilitator.currentLocale)?.language?.takeIf { lang ->
            suggestions.any { !it.word.equals(typed, ignoreCase = true) && TastaText.strip(it.word) == typed.lowercase()
                && it.sourceDict.mLocale?.language == lang }
        }
        val hasUnhyphenatedTwin = suggestions.any { !it.isEmoji && '-' !in it.word && it.score > 0
            && (TastaText.isDiacriticVariant(typed, it.word) || it.word.equals(typed, ignoreCase = true))
            && mDictionaryFacilitator.getMainDictFrequency(it.word.lowercase()) >= TastaRank.HYPHEN_TWIN_FREQUENCY }
        for ((i, info) in suggestions.withIndex()) {
            if (ranked >= TastaRank.CANDIDATES) break
            if (info.isEmoji || info.isKindOf(SuggestedWordInfo.KIND_SHORTCUT) || info.word.contains(' ') || info.score <= 0) continue
            // the typed word itself is not ranked, but a version of it with capitals the user did not type is (Maine, CND)
            if (info.word.equals(typed, ignoreCase = true) && !(TastaRank.isAcronym(info.word) && !TastaRank.isAcronym(typed))
                && !(plainLowercase && TastaRank.addsCapital(typed, info.word))) continue
            ranked++
            val normalized = BinaryDictionaryUtils.calcNormalizedScore(typed, info.word, info.score)
            val otherLanguageFix = info.isKindOf(SuggestedWordInfo.KIND_WHITELIST) && preferredLanguage != null
                && info.sourceDict.mLocale != null && info.sourceDict.mLocale.language != preferredLanguage
            val score = if (otherLanguageFix) -9f
                else TastaRank.score(typed, info.word, normalized, mDictionaryFacilitator.getMainDictFrequency(info.word.lowercase()), plainLowercase, hasUnhyphenatedTwin)
            if (score != normalized) ruleApplied = true
            if (firstIndex < 0) { firstIndex = i; firstScore = score }
            if (score > best) { best = score; bestIndex = i }
        }
        // no Tasta rule matched any candidate: keep the decoder's order
        if (bestIndex >= 0 && !ruleApplied && firstIndex == 0)
            tastaSwapContextRival(typed, suggestions, 0, ngramContext)?.let { suggestions.add(0, suggestions.removeAt(it)) }
        if (bestIndex < 0 || !ruleApplied) return if (firstIndex == 0) suggestions[0].word to firstScore else null
        tastaSwapContextRival(typed, suggestions, bestIndex, ngramContext)?.let { bestIndex = it }
        // never in front of the typed word itself (in any case): "but" stays ahead of "buy"
        if (bestIndex > firstIndex) suggestions.add(firstIndex, suggestions.removeAt(bestIndex))
        return suggestions[firstIndex].word to best
    }

    /**
     * Tasta: a swapped-letter correction (ro -> or) that never follows the previous word gives way to another
     * correction one slip away that clearly does (Te ro -> rog, used fo -> for, she neded -> needed).
     * Any other correction gives way only when it never followed the previous word at all (whatever coes: comes, not does).
     * Returns the index of that word in [suggestions], or null.
     */
    private fun tastaSwapContextRival(typed: String, suggestions: List<SuggestedWordInfo>, bestIndex: Int, ngramContext: NgramContext): Int? {
        val best = suggestions[bestIndex]
        val swap = TastaRank.isTransposition(typed, best.word)
        if (!(if (swap) TastaTune.swapContext else TastaTune.contextRival) || ngramContext.isNthPrevWordBeginningOfSentence(1)) return null
        val previous = ngramContext.getNthPrevWord(1)?.toString()?.takeIf { p -> p.isNotEmpty() && p.all { it.isLetter() || it == '-' || it == '\'' } }
            ?: return null
        val languages = tastaSlipLanguages(suggestions)
        languages.forEach { TastaPairs.prepare(it) }
        if (languages.isEmpty() || languages.any { !TastaPairs.isReady(it) }) return null
        fun pair(w: String) = languages.maxOf { TastaPairs.pairCount(it, previous, w) }
        val bestPair = pair(best.word)
        var rival = -1
        var rivalPair = 0L
        for ((i, info) in suggestions.withIndex()) {
            if (i == bestIndex || info.isEmoji || info.sourceDict.mDictType != Dictionary.TYPE_MAIN || ' ' in info.word
                || info.word.equals(typed, ignoreCase = true) || info.word.equals(best.word, ignoreCase = true)
                || info.score < best.score * TastaTune.swapContextScore || !tastaOneSlip(typed, info.word)) continue
            val p = pair(info.word)
            if (p > rivalPair) { rivalPair = p; rival = i }
        }
        if (rival < 0 || rivalPair < TastaTune.swapContextMin || bestPair * TastaTune.swapContextRatio >= rivalPair) return null
        // any other correction only when it never followed the previous word (de succe: success -> succes)
        if (!swap && bestPair > 0) return null
        return rival
    }

    /**
     * Tasta: the Romanian dictionary keeps the spelling before 1993 next to the modern one (cînd / când, sînt / sunt,
     * întîmplat / întâmplat). Only the modern one is offered, unless the user writes î inside words.
     */
    private fun tastaDropOldSpellings(typed: String, suggestions: ArrayList<SuggestedWordInfo>) {
        if (!TastaTune.dropOldSpellings || typed.drop(1).lowercase().contains('î')) return
        suggestions.removeAll { !it.isEmoji && it.word.drop(1).lowercase().contains('î') && tastaIsOldSpelling(it.word) }
    }

    /** Tasta: sînt and its forms, or an î inside the word whose â twin is about as common (cînd: când) */
    private fun tastaIsOldSpelling(word: String): Boolean {
        val w = word.lowercase()
        if (w.startsWith("sînt")) return true
        for (k in 1 until w.length - 1) {
            if (w[k] != 'î' || w[k - 1] == '-' || w[k - 1] == ' ') continue
            val old = mDictionaryFacilitator.getFrequencyByLanguage(w)["ro"] ?: return false
            val twin = mDictionaryFacilitator.getFrequencyByLanguage(w.substring(0, k) + 'â' + w.substring(k + 1))["ro"] ?: continue
            return twin >= old - TastaTune.oldSpellingMargin
        }
        return false
    }

    /** Tasta: one letter added, left out or replaced (case ignored) */
    private fun tastaOneSlip(a: String, b: String): Boolean {
        var x = a.lowercase()
        var y = b.lowercase()
        if (x == y) return true
        if (kotlin.math.abs(x.length - y.length) > 1) return false
        if (x.length == y.length) return x.indices.count { x[it] != y[it] } <= 1
        if (x.length > y.length) { val t = x; x = y; y = t }
        return y.indices.any { y.removeRange(it, it + 1) == x }
    }

    /** Tasta: index of the only word in [suggestions] within one slip of the unknown [typed] word, or -1 */
    /**
     * Tasta: moves the most common completions of [typed] (words that start with it, diacritics and case ignored)
     * right behind the first suggestion, so they show in the strip. The first suggestion (the autocorrection, or the
     * word in the middle) stays where it is; with an autocorrection the typed word takes one side slot, so only one
     * completion is moved.
     */
    private fun tastaPromoteCompletions(wordComposer: WordComposer, typed: String, suggestions: ArrayList<SuggestedWordInfo>,
            hasAutoCorrection: Boolean, ngramContext: NgramContext) {
        val slots = if (hasAutoCorrection) minOf(1, TastaTune.completionSlots) else TastaTune.completionSlots
        if (slots <= 0 || suggestions.size < 2) return
        if (!wordComposer.isComposingWord || wordComposer.isResumed || wordComposer.isBatchMode || wordComposer.hasDigits()) return
        if (typed.codePointCount(0, typed.length) < TastaTune.completionMinLetters) return
        val prefix = TastaText.strip(typed)
        val first = suggestions[0].word
        var cT = TastaPerf.start()
        // in the language being typed; a word of the other language only when it is much more common (la -> lapte, not last)
        val language = mDictionaryFacilitator.preferredLocale?.language
        // the same words are scored several times below: each lookup asks every dictionary, so remember the answers
        val frequencies = HashMap<String, Int>()
        var tFreq = 0L
        var tPair = 0L
        var tScore = 0L
        fun frequency(w: String): Int = frequencies.getOrPut(w) {
            val t0 = System.nanoTime()
            val byLanguage = mDictionaryFacilitator.getFrequencyByLanguage(w.lowercase()) + mDictionaryFacilitator.getFrequencyByLanguage(w)
            val here = if (language == null) null else byLanguage[language]
            (here ?: ((byLanguage.values.maxOrNull() ?: -1) - if (language == null) 0 else TastaTune.completionOtherLanguagePenalty))
                .also { tFreq += System.nanoTime() - t0 }
        }
        val pairFrequencies = HashMap<String, Int>()
        fun pairFrequency(w: String): Int = pairFrequencies.getOrPut(w) {
            val t0 = System.nanoTime()
            tastaPairFrequency(ngramContext, w).also { tPair += System.nanoTime() - t0 }
        }
        // after a word, a completion the previous word predicts (a stored word pair) goes first (de ce, vreau să)
        val hasPrev = ngramContext.getNthPrevWord(1)?.isNotEmpty() == true && !ngramContext.isNthPrevWordBeginningOfSentence(1)
        // the previous word's stored pairs in each language, as candidates and scores (bine -> ai, vreau -> să)
        val pairs = HashMap<String, Int>()
        val locales = LinkedHashSet<java.util.Locale>()
        mDictionaryFacilitator.preferredLocale?.let { locales.add(it) }
        suggestions.forEach { s -> s.sourceDict.mLocale?.let { if (s.sourceDict.mDictType == Dictionary.TYPE_MAIN) locales.add(it) } }
        // ranked by how often each word follows the previous one in subtitles, when those counts are open
        val contextLanguages = locales.map { it.language }.distinct()
        contextLanguages.forEach { TastaPairs.prepare(it); TastaStarts.prepare(it) }
        val context = hasPrev && TastaTune.completionContext && contextLanguages.isNotEmpty()
                && contextLanguages.all { TastaPairs.isReady(it) }
        val tablePairs = HashMap<String, Int>()
        if (hasPrev) {
            val prev = ngramContext.getNthPrevWord(1).toString()
            if (context) for (language in contextLanguages) {
                val line = TastaPairs.line(language, prev.lowercase()) ?: continue
                var added = 0
                // followers starting with another plain letter are skipped without being read as words
                line.forEachNext(prefix[0].takeIf { it.code < 0x80 }) { t, _ ->
                    if (added >= TastaTune.completionFromPairs) return@forEachNext false
                    if (t.length <= typed.length || t[0] != prefix[0] && TastaText.strip(t.substring(0, 1)) != prefix.substring(0, 1)) return@forEachNext true
                    if (!TastaText.strip(t).startsWith(prefix)) return@forEachNext true
                    if (mDictionaryFacilitator.getFrequencyByLanguage(t).isEmpty()) return@forEachNext true // not a dictionary word
                    if (t !in pairs) pairs[t] = -1
                    added++
                    true
                }
            }
            if (!context) for (locale in locales) {
                for (p in setOf(prev, prev.lowercase())) {
                    for (t in tastaPairTargets(locale.language, p)) {
                        if (t.length <= typed.length || !TastaText.strip(t).startsWith(prefix)) continue
                        val f = mDictionaryFacilitator.getNgramFrequencyInLanguage(locale.language, p, t)
                        if (f > (pairs[t] ?: -1)) pairs[t] = f
                    }
                }
            }
            // what the last TWO words predict (TastaNextWords) counts as a strong pair: ce mai f -> faci
            val before = ngramContext.getNthPrevWord(2)?.toString()
            if (TastaTune.completionFromTable && !before.isNullOrEmpty() && !ngramContext.isNthPrevWordBeginningOfSentence(2)) {
                for ((t, score) in TastaNextWords.lookupOwn(locales.mapTo(LinkedHashSet()) { it.language }, before, prev)) {
                    if (t.length <= typed.length || !TastaText.strip(t).startsWith(prefix)) continue
                    val f = TastaTune.completionTableBase + score / 20
                    if (f > (pairs[t] ?: -1)) pairs[t] = f
                    if (f > (tablePairs[t] ?: -1)) tablePairs[t] = f
                }
            }
        }
        val prevWord = if (hasPrev) ngramContext.getNthPrevWord(1).toString() else ""
        fun completionScore(w: String): Int {
            val f = frequency(w)
            if (!hasPrev) return f
            if (context) {
                val lp = TastaPairs.cachedLogProbability(contextLanguages, prevWord, w)
                if (lp != null) {
                    val ctx = (TastaTune.completionContextBase + TastaTune.completionContextSlope * lp).toInt()
                    val table = maxOf(tablePairs[w] ?: -1, tablePairs[w.lowercase()] ?: -1)
                    return if (table >= 0) maxOf(ctx, table + TastaTune.completionPairBonus) else ctx
                }
            }
            val pair = maxOf(pairFrequency(w), pairs[w] ?: -1, pairs[w.lowercase()] ?: -1)
            return if (pair >= 0) maxOf(f, pair + TastaTune.completionPairBonus) else f - TastaTune.completionNoPairPenalty
        }
        TastaPerf.end("c1-pairs", cT)
        cT = TastaPerf.start()
        // words from the whole dictionary that start with what was typed, which the decoder may not have listed
        val oneScale = TastaTune.completionOneScale && typed.length <= TastaTune.completionOneScaleLetters && typed.all { it.isLetter() }
                && (if (hasPrev) context else contextLanguages.isNotEmpty() && contextLanguages.all { TastaPairs.isReady(it) })
        val indexLimit = if (oneScale) maxOf(TastaTune.completionFromIndex, 20) else TastaTune.completionFromIndex
        val fromIndex = ArrayList<SuggestedWordInfo>()
        val listed = suggestions.mapTo(HashSet()) { it.word.lowercase() }
        if (TastaTune.completionFromIndex > 0) {
            for (locale in locales) {
                TastaCompletions.prepare(locale)
                val source = suggestions.firstOrNull { it.sourceDict.mDictType == Dictionary.TYPE_MAIN && it.sourceDict.mLocale == locale }?.sourceDict
                    ?: suggestions[0].sourceDict
                for ((w, _) in TastaCompletions.complete(locale.language, typed, indexLimit)) {
                    if (w.length <= typed.length || !listed.add(w.lowercase())) continue
                    val shown = if (typed[0].isUpperCase() && w[0].isLowerCase()) w.replaceFirstChar { it.uppercaseChar() } else w
                    fromIndex.add(SuggestedWordInfo(shown, "", 0, SuggestedWordInfo.KIND_COMPLETION, source,
                        SuggestedWordInfo.NOT_AN_INDEX, SuggestedWordInfo.NOT_A_CONFIDENCE))
                }
            }
        }
        val pairSource = suggestions.firstOrNull { it.sourceDict.mDictType == Dictionary.TYPE_MAIN }?.sourceDict ?: suggestions[0].sourceDict
        for (w in pairs.keys) {
            if (!listed.add(w.lowercase())) continue
            val shown = if (typed[0].isUpperCase() && w[0].isLowerCase()) w.replaceFirstChar { it.uppercaseChar() } else w
            fromIndex.add(SuggestedWordInfo(shown, "", 0, SuggestedWordInfo.KIND_COMPLETION, pairSource,
                SuggestedWordInfo.NOT_AN_INDEX, SuggestedWordInfo.NOT_A_CONFIDENCE))
        }
        cT = TastaPerf.lap("c2-index", cT)
        // After 1-6 letters: every free slot goes to the likeliest word, on one scale. A word that starts with the typed letters
        // counts as its probability after the previous words, a look-alike (vr: or) as a small part of it (a slip), the typed
        // letters with diacritics or a hyphen (va: vă, ia: i-a) a bit more: the word may be finished. Before, the first look-alike always kept its slot.
        if (oneScale) {
            val firstInfo = suggestions[0]
            val keepFirst = hasAutoCorrection || firstInfo.isEmoji || ' ' in first || firstInfo.isKindOf(SuggestedWordInfo.KIND_SHORTCUT)
            val free = if (keepFirst) 1 else 2
            // the more letters fit a word, the less likely one of them is a slip (theor: theory, not there)
            val slipFactor = if (typed.length <= 3) TastaTune.completionSlipFactor else TastaTune.completionSlipFactorLong
            // and the same letters with diacritics are most likely the word itself, even a rare one (la geaca: geacă, not grade);
            // not with a hyphen (nati: național, not n-ați)
            fun respellingFactor(w: String) = if (typed.length <= 3 || '-' in w) TastaTune.completionRespellingFactor
                else TastaTune.completionRespellingFactorLong
            val typedKnown = mDictionaryFacilitator.getMainDictFrequency(typed.lowercase()) >= 0
            // first word: how often it starts a sentence, and the language of the sentence before (T: Trebuie or The)
            val atStart = ngramContext.isNthPrevWordBeginningOfSentence(1)
            val preferredLanguage = mDictionaryFacilitator.preferredLocale?.language
            if (atStart) TastaStarts.atStart(preferredLanguage)
            else if (hasPrev && ngramContext.isNthPrevWordBeginningOfSentence(2)) TastaStarts.afterStart()
            val otherLanguagePenalty = TastaStarts.otherLanguagePenalty()
            fun score(w: String): Double? {
                val lp = (if (hasPrev) TastaPairs.cachedLogProbability(contextLanguages, prevWord, w)
                    else if (TastaTune.completionStarts) TastaStarts.logProbability(contextLanguages, preferredLanguage, w, atStart, otherLanguagePenalty)
                    else TastaPairs.bestLogProbability(contextLanguages, null, w)) ?: return null
                val table = maxOf(tablePairs[w] ?: -1, tablePairs[w.lowercase()] ?: -1)
                val p = if (table < 0) lp
                    else kotlin.math.ln(kotlin.math.exp(lp) + 0.6 * (table - TastaTune.completionTableBase) * 20 / 1000.0)
                if (w.length > typed.length && TastaText.strip(w).startsWith(prefix)) return p
                if (w.equals(typed, ignoreCase = true)) return if (typedKnown) null else p // tom: Tom, but not he: HE
                return p + if (TastaText.strip(w).replace("-", "") == prefix) respellingFactor(w) else slipFactor
            }
            val taken = HashSet<String>()
            if (keepFirst) taken.add(first.lowercase())
            val best = ((if (keepFirst) suggestions.drop(1) else suggestions) + fromIndex)
                .filter { !it.isEmoji && !it.isKindOf(SuggestedWordInfo.KIND_SHORTCUT) && ' ' !in it.word }
                .mapNotNull { info -> score(info.word)?.let { info to it } }
                .sortedByDescending { it.second }
                .filter { taken.add(it.first.word.lowercase()) }
                .take(free).map { it.first }
            TastaPerf.lap("c3-onescale", cT)
            if (best.isEmpty()) return
            suggestions.removeAll(best.toSet())
            suggestions.addAll(if (keepFirst) 1 else 0, best)
            return
        }
        val completions = (suggestions.drop(1) + fromIndex).filter { info ->
            val w = info.word
            !info.isEmoji && !info.isKindOf(SuggestedWordInfo.KIND_SHORTCUT) && w.length > typed.length
                && !w.equals(first, ignoreCase = true) && ' ' !in w && TastaText.strip(w).startsWith(prefix)
        }.filter { maxOf(frequency(it.word), pairFrequency(it.word), pairs[it.word.lowercase()] ?: -1) >= TastaTune.completionMinFrequency }
            .map { val t0 = System.nanoTime(); (it to completionScore(it.word)).also { tScore += System.nanoTime() - t0 } }
            .sortedByDescending { it.second }
        cT = TastaPerf.lap("c3-score", cT)
        TastaPerf.end("c3a-freq", System.nanoTime() - tFreq)
        TastaPerf.end("c3b-pairfreq", System.nanoTime() - tPair)
        TastaPerf.end("c3c-score(incl a,b)", System.nanoTime() - tScore)
        if (completions.isEmpty()) return
        val seen = HashSet<String>()
        val queue = completions.filter { seen.add(it.first.word.lowercase()) }.toMutableList()
        // a completion only takes the place of a less common word (Hau: Hai stays before Hăui)
        val others = suggestions.drop(1).filter { o -> queue.none { it.first === o } }
        val typedLetters = typed.codePointCount(0, typed.length)
        // what was typed is already a word (we, Ton): its look-alikes (se, Tom) are as likely as a longer word
        val typedIsWord = mDictionaryFacilitator.getFrequencyByLanguage(typed.lowercase()).isNotEmpty()
        val correctionBonus = when {
            typedIsWord -> 0
            typedLetters <= 2 -> TastaTune.completionCorrectionBonus
            typedLetters == 3 -> TastaTune.completionCorrectionBonus3
            else -> TastaTune.completionCorrectionBonus4
        }
        val chosen = ArrayList<SuggestedWordInfo>()
        var k = 0
        while (chosen.size < slots && queue.isNotEmpty()) {
            val other = others.getOrNull(k)
            if (other != null && !other.isEmoji
                    && frequency(other.word) + correctionBonus >= queue[0].second) {
                k++ // that word keeps its slot
                if (k >= slots) break
                continue
            }
            chosen.add(queue.removeAt(0).first)
        }
        if (chosen.isEmpty()) return
        suggestions.removeAll(chosen.toSet())
        suggestions.addAll(minOf(1 + k, suggestions.size), chosen)
    }

    /**
     * Tasta: for a word typed with a final "a" that exists with both a and ă (fata: fața / față, clipa / clipă),
     * picks the form from context ([TastaFinalA]) when the user does not type diacritics.
     * Returns the new autocorrection state, or null if nothing changed.
     */
    private fun tastaFinalA(wordComposer: WordComposer, typed: String, suggestions: ArrayList<SuggestedWordInfo>,
            hasAutoCorrection: Boolean, ngramContext: NgramContext): Boolean? {
        if (!TastaTune.finalA || typesDiacritics()) return null
        if (!wordComposer.isComposingWord || wordComposer.isResumed || wordComposer.isBatchMode || wordComposer.hasDigits()) return null
        if (typed.length < 3 || typed.last() != 'a' || typed.drop(1).any { it.isUpperCase() }) return null
        if (ExcludedWords.isKeptAsTyped(typed)) return null
        if (mDictionaryFacilitator.preferredLocale?.language != "ro") return null
        val candidate = if (hasAutoCorrection) suggestions.firstOrNull()?.word ?: return null else typed
        if (candidate.length < 3 || (candidate.last() != 'a' && candidate.last() != 'ă')) return null
        val prev = if (ngramContext.isNthPrevWordBeginningOfSentence(1)) null
            else ngramContext.getNthPrevWord(1)?.toString()?.takeIf { it.isNotEmpty() }
        val first = if (TastaTune.finalAFirstLook) TastaFinalA.firstLook(candidate, prev) else null
        val odds = first?.takeIf { kotlin.math.abs(it) > TastaTune.finalAFirstMargin }
            ?: TastaFinalA.logOdds(candidate, prev, null) ?: return null
        val wanted = when {
            odds > TastaTune.finalAMargin -> 'ă'
            odds < -TastaTune.finalAMargin -> 'a'
            else -> return null
        }
        if (candidate.last() == wanted) return null
        val target = candidate.dropLast(1) + wanted
        if (mDictionaryFacilitator.getMainDictFrequency(target.lowercase()) < 0) return null
        if (target == typed) return false // what was typed is right: no autocorrection
        val existing = suggestions.indexOfFirst { it.word == target }
        val info = if (existing >= 0) suggestions.removeAt(existing)
            else SuggestedWordInfo(target, "", suggestions.firstOrNull()?.score ?: 0, SuggestedWordInfo.KIND_CORRECTION,
                suggestions.firstOrNull()?.sourceDict ?: Dictionary.DICTIONARY_USER_TYPED,
                SuggestedWordInfo.NOT_AN_INDEX, SuggestedWordInfo.NOT_A_CONFIDENCE)
        suggestions.add(0, info)
        return true
    }

    /** Tasta: see [TastaTwoSlips]; the word to autocorrect to, or null */
    private fun tastaTwoSlips(wordComposer: WordComposer, typed: String, suggestions: List<SuggestedWordInfo>, ngramContext: NgramContext): SuggestedWordInfo? {
        if (!TastaTune.twoSlips) return null
        if (!wordComposer.isComposingWord || wordComposer.isResumed || wordComposer.isBatchMode || wordComposer.hasDigits()) return null
        if (typed.length < 3 || typed.any { !it.isLetter() }) return null
        val doubledCapital = typed[0].isUpperCase() && typed[1].lowercaseChar() == typed[0].lowercaseChar()
        // a capital typed by hand is a name (Yanni, Sami): left alone, except a capital tapped twice (TTom) and the
        // capital that starts a sentence (Wy -> Why), which is then only fixed to a lowercase word
        val sentenceStart = typed[0].isUpperCase() && !doubledCapital
            && TastaTune.twoSlipsSentenceStart && (ngramContext.isBeginningOfSentenceContext || wordComposer.wasAutoCapitalized())
        if (typed[0].isUpperCase() && !doubledCapital && !sentenceStart) return null
        if (typed.drop(1).any { it.isUpperCase() }) return null
        if (ExcludedWords.isKeptAsTyped(typed)) return null
        val lower = typed.lowercase()
        val typedFrequency = maxOf(mDictionaryFacilitator.getMainDictFrequency(lower),
            mDictionaryFacilitator.getMainDictFrequency(lower.replaceFirstChar { it.uppercaseChar() }))
        if (typedFrequency >= 0 && !(TastaTune.rareTyped && typedFrequency <= TastaTune.rareTypedMax)) return null
        // the user's own words (history, contacts) are never rare typos
        if (typedFrequency >= 0 && suggestions.any { it.word.equals(typed, ignoreCase = true) && it.sourceDict.mDictType != Dictionary.TYPE_MAIN }) return null
        val languages = tastaSlipLanguages(suggestions)
        val best = (if (typedFrequency >= 0) tastaRareFix(lower, typedFrequency, languages) else tastaSlipFix(lower, languages,
            if (ngramContext.isNthPrevWordBeginningOfSentence(1)) null else ngramContext.getNthPrevWord(1)?.toString()?.takeIf { it.isNotEmpty() })) ?: return null
        if (sentenceStart && best[0].isUpperCase()) return null
        val word = if (doubledCapital || sentenceStart) best.replaceFirstChar { it.uppercaseChar() } else best
        suggestions.firstOrNull { it.word == word }?.let { return it }
        return SuggestedWordInfo(word, "", suggestions.firstOrNull()?.score ?: 0, SuggestedWordInfo.KIND_CORRECTION,
            suggestions.firstOrNull { it.sourceDict.mDictType == Dictionary.TYPE_MAIN }?.sourceDict ?: Dictionary.DICTIONARY_USER_TYPED,
            SuggestedWordInfo.NOT_AN_INDEX, SuggestedWordInfo.NOT_A_CONFIDENCE)
    }

    /** the languages to look for slips in: the one being typed, the main one, and those of the suggestions */
    private fun tastaSlipLanguages(suggestions: List<SuggestedWordInfo>): Set<String> {
        val languages = LinkedHashSet<String>()
        mDictionaryFacilitator.preferredLocale?.let { languages.add(it.language) }
        languages.add(mDictionaryFacilitator.mainLocale.language)
        suggestions.forEach { s -> s.sourceDict.mLocale?.let { if (s.sourceDict.mDictType == Dictionary.TYPE_MAIN) languages.add(it.language) } }
        // every enabled language: in a Romanian sentence the decoder may list no English word at all (osrrry -> sorry)
        if (TastaTune.twoSlipsAllLanguages) languages.addAll(mDictionaryFacilitator.getLanguages())
        languages.forEach { TastaCompletions.prepare(java.util.Locale.forLanguageTag(it)) }
        return languages
    }

    /** the common word up to two slips from [lower] that clearly beats the others (see [TastaTwoSlips]), or null */
    private fun tastaSlipFix(lower: String, languages: Set<String>, previous: String? = null,
            minFrequency1: Int = TastaTune.twoSlipsFrequency1): String? {
        val candidates = TastaTwoSlips.candidates(lower, languages)
        if (candidates.isEmpty()) return null
        val fewest = candidates[0].slips
        val same = candidates.filter { it.slips == fewest }
        val best = same[0]
        val rival = same.drop(1).firstOrNull { !(TastaTune.twoSlipsInflections && isInflection(best.word, it.word)) }
        val second = rival?.frequency ?: -1000
        var (minFrequency, margin) = if (fewest <= 1) minFrequency1 to TastaTune.twoSlipsMargin1
            else TastaTune.twoSlipsFrequency2 to TastaTune.twoSlipsMargin2
        // two swapped letters are the likelier slip: a swap fix needs a smaller lead over a rival that isn't one (aws -> was, not as)
        val key = TastaText.strip(lower)
        if (fewest <= 1 && TastaRank.isTransposition(key, TastaText.strip(best.word.lowercase()))
                && (rival == null || !TastaRank.isTransposition(key, TastaText.strip(rival.word.lowercase()))))
            margin = minOf(margin, TastaTune.twoSlipsSwapMargin)
        if (best.frequency < minFrequency) return null
        if (best.frequency - second < margin) return tastaSlipTieBreak(same, minFrequency, previous, languages)
        return best.word
    }

    /**
     * Tasta: two or more common words as many slips away (astaim: știam / ăștia; gao: go / ago): the one that clearly
     * follows the previous word more often, and has been seen after it (Amândoi știam, minutes ago), or null
     */
    private fun tastaSlipTieBreak(same: List<TastaTwoSlips.Candidate>, minFrequency: Int, previous: String?, languages: Set<String>): String? {
        if (!TastaTune.twoSlipsContext || previous == null || !previous.all { it.isLetter() || it == '-' || it == '\'' }) return null
        languages.forEach { TastaPairs.prepare(it) }
        if (languages.any { !TastaPairs.isReady(it) }) return null
        val top = same[0].frequency
        val pool = same.filter { it.frequency >= minFrequency && it.frequency >= top - TastaTune.twoSlipsContextRange }
        if (pool.size < 2) return null
        val scored = pool.mapNotNull { c -> TastaPairs.bestLogProbability(languages, previous, c.word)?.let { c.word to it } }
            .sortedByDescending { it.second }
        if (scored.size < 2 || scored[0].second - scored[1].second < TastaTune.twoSlipsContextLead) return null
        if (languages.none { TastaPairs.pairCount(it, previous, scored[0].first) > 0 }) return null
        return scored[0].first
    }

    /** see [TastaTune.swapOverDecoder]: the word to put first instead of the current correction, or null */
    /**
     * Tasta: [typed] is an unknown capitalized word one slip (two from five letters) from a single word of
     * [TastaText.ENGLISH_CAPITALS] and no closer than the correction so far; null if none or no English dictionary.
     */
    private fun tastaCapitalWord(wordComposer: WordComposer, typed: String, suggestions: List<SuggestedWordInfo>,
            hasAutoCorrection: Boolean): SuggestedWordInfo? {
        if (!wordComposer.isComposingWord || wordComposer.isResumed || wordComposer.isBatchMode || wordComposer.hasDigits()) return null
        if (typed.length < 4 || !typed[0].isUpperCase() || !typed.drop(1).all { it.isLetter() && it.isLowerCase() }) return null
        if (ExcludedWords.isKeptAsTyped(typed)) return null
        if ("en" !in mDictionaryFacilitator.languages) return null
        if (mDictionaryFacilitator.getMainDictFrequency(typed) >= 0 || mDictionaryFacilitator.getMainDictFrequency(typed.lowercase()) >= 0) return null
        // the same letters with diacritics are a word (Franta -> Franța): Romanian, not a typo
        if (suggestions.any { !it.isEmoji && TastaText.isDiacriticVariant(typed, it.word) }) return null
        val limit = if (typed.length >= 5) 2 else 1
        var best: String? = null
        var bestDistance = Int.MAX_VALUE
        var ties = 0
        for (w in TastaText.ENGLISH_CAPITALS) {
            val d = TastaText.nearMissDistance(typed, w)
            if (d > limit) continue
            if (d < bestDistance) { best = w; bestDistance = d; ties = 0 } else if (d == bestDistance) ties++
        }
        val word = best ?: return null
        if (ties > 0 || mDictionaryFacilitator.getMainDictFrequency(word) < 0) return null
        if (hasAutoCorrection) {
            val current = suggestions.firstOrNull() ?: return null
            if (current.word == word) return null
            // a closer correction stays (only names give way: Mandy for Mnday is two slips, Monday one)
            if (TastaText.nearMissDistance(typed, current.word) < bestDistance) return null
        }
        val source = suggestions.firstOrNull { it.sourceDict.mDictType == Dictionary.TYPE_MAIN }?.sourceDict ?: return null
        return suggestions.firstOrNull { it.word == word } ?: SuggestedWordInfo(word, "", suggestions.first().score,
            SuggestedWordInfo.KIND_CORRECTION, source, SuggestedWordInfo.NOT_AN_INDEX, SuggestedWordInfo.NOT_A_CONFIDENCE)
    }

    private fun tastaSwapOverCorrection(wordComposer: WordComposer, typed: String, suggestions: List<SuggestedWordInfo>): SuggestedWordInfo? {
        if (!wordComposer.isComposingWord || wordComposer.isResumed || wordComposer.isBatchMode || wordComposer.hasDigits()) return null
        if (typed.length < 3 || typed.any { !it.isLetter() } || typed.drop(1).any { it.isUpperCase() }) return null
        // a capital typed by hand in the middle of a sentence is a name
        if (typed[0].isUpperCase() && !wordComposer.wasAutoCapitalized()) return null
        if (ExcludedWords.isKeptAsTyped(typed)) return null
        val lower = typed.lowercase()
        // a word in lowercase is meant; a name the dictionary only has with a capital is not (ady -> Ady: day)
        if (mDictionaryFacilitator.getMainDictFrequency(lower) >= 0) return null
        if (typed[0].isLowerCase() && mDictionaryFacilitator.getFrequencyByLanguage(lower).isNotEmpty()
                && !TastaTune.swapOverNames) return null
        val current = suggestions.firstOrNull() ?: return null
        // the user's own words (contacts, history) are left alone
        if (current.sourceDict.mDictType != Dictionary.TYPE_MAIN) return null
        val key = TastaText.strip(lower)
        // the typed letters are a word once diacritics are added (sapte -> șapte, not spate)
        val languages = tastaSlipLanguages(suggestions)
        if (languages.any { TastaCompletions.exact(it, key) != null }) return null
        val currentKey = TastaText.strip(current.word.lowercase())
        if (TastaRank.isTransposition(key, currentKey)) return null
        val best = TastaTwoSlips.candidates(lower, languages)
            .filter { it.slips == 1 && TastaRank.isTransposition(key, TastaText.strip(it.word.lowercase()))
                // lowercase letters are not swapped into a name (shae -> Shea)
                && !(typed[0].isLowerCase() && it.word[0].isUpperCase()) }
            .maxByOrNull { it.frequency } ?: return null
        if (TastaText.strip(best.word.lowercase()) == currentKey) return null
        val currentFrequency = maxOf(languages.mapNotNull { TastaCompletions.exact(it, currentKey)?.second }.maxOrNull() ?: -1,
            mDictionaryFacilitator.getMainDictFrequency(current.word.lowercase()), 0)
        if (best.frequency < currentFrequency + TastaTune.swapOverDecoderLead) return null
        val word = if (typed[0].isUpperCase()) best.word.replaceFirstChar { it.uppercaseChar() } else best.word
        suggestions.firstOrNull { it.word == word }?.let { return it }
        return SuggestedWordInfo(word, "", current.score, SuggestedWordInfo.KIND_CORRECTION,
            suggestions.firstOrNull { it.sourceDict.mDictType == Dictionary.TYPE_MAIN }?.sourceDict ?: Dictionary.DICTIONARY_USER_TYPED,
            SuggestedWordInfo.NOT_AN_INDEX, SuggestedWordInfo.NOT_A_CONFIDENCE)
    }

    /** the main dictionary frequency of [w] in lowercase, capitalized or as given, whichever is highest */
    private fun tastaAnyFrequency(w: String) = maxOf(mDictionaryFacilitator.getMainDictFrequency(w.lowercase()),
        mDictionaryFacilitator.getMainDictFrequency(w.lowercase().replaceFirstChar { it.uppercaseChar() }), mDictionaryFacilitator.getMainDictFrequency(w))

    /** see [TastaTune.swappedCapital]: the word with its first two letters swapped and capitalized, or null */
    private fun tastaSwappedCapital(wordComposer: WordComposer, typed: String, suggestions: List<SuggestedWordInfo>): SuggestedWordInfo? {
        if (!wordComposer.isComposingWord || wordComposer.isResumed || wordComposer.isBatchMode || wordComposer.hasDigits()) return null
        if (typed.length < 2 || !typed.all { it.isLetter() } || !typed[0].isLowerCase() || !typed[1].isUpperCase()
            || typed.drop(2).any { !it.isLowerCase() }) return null
        if (mDictionaryFacilitator.getMainDictFrequency(typed) >= 0 || ExcludedWords.isKeptAsTyped(typed)) return null
        val swapped = (typed[1].toString() + typed[0] + typed.substring(2)).lowercase()
        val key = TastaText.strip(swapped)
        // the decoder's word with those letters (diacritics and a hyphen allowed: Craciunul -> Crăciunul, eCai -> Ce-ai)
        var best: SuggestedWordInfo? = null
        for (s in suggestions) {
            if (s.isEmoji || s.isKindOf(SuggestedWordInfo.KIND_SHORTCUT) || ' ' in s.word) continue
            if (TastaText.strip(s.word.lowercase()).replace("-", "") != key) continue
            if (best == null || s.score > best.score) best = s
        }
        val word = best?.word ?: swapped.takeIf { w ->
            mDictionaryFacilitator.getMainDictFrequency(w) >= 0 || mDictionaryFacilitator.getMainDictFrequency(w.replaceFirstChar { it.uppercaseChar() }) >= 0
        } ?: return null
        val capital = word.replaceFirstChar { it.uppercaseChar() }
        if (best != null) return best.copy(word = capital)
        return SuggestedWordInfo(capital, "", suggestions.firstOrNull()?.score ?: 0, SuggestedWordInfo.KIND_CORRECTION,
            suggestions.firstOrNull { it.sourceDict.mDictType == Dictionary.TYPE_MAIN }?.sourceDict ?: Dictionary.DICTIONARY_USER_TYPED,
            SuggestedWordInfo.NOT_AN_INDEX, SuggestedWordInfo.NOT_A_CONFIDENCE)
    }

    /** the main dictionary has [word] with its capital, more often than in lowercase (Franța 105, franța 80) */
    private fun isProperNoun(word: String): Boolean {
        if (word.isEmpty() || !word[0].isUpperCase() || word.drop(1).any { it.isUpperCase() }) return false
        val capital = mDictionaryFacilitator.getMainDictFrequency(word)
        return capital >= 0 && capital > mDictionaryFacilitator.getMainDictFrequency(word.lowercase())
    }

    /** two forms of one word: same start, one or two letters more or less at the end (password / passwords) */
    private fun isInflection(a: String, b: String): Boolean {
        var x = TastaText.strip(a); var y = TastaText.strip(b)
        if (x.length > y.length) { val t = x; x = y; y = t }
        return x.length >= 4 && y.startsWith(x.dropLast(1)) && y.length - x.length <= 2
    }

    /** a rare dictionary word one slip from a far more common one (olace -> place), or null */
    private fun tastaRareFix(lower: String, typedFrequency: Int, languages: Set<String>): String? {
        if (lower.length < 4) return null
        // same length (olace -> place, axum -> acum) or a key tapped twice (cassa -> casa): a real word one letter
        // longer or shorter than another is usually meant (raining / training, retur / return, sup / up)
        val key = TastaText.strip(lower)
        val same = TastaTwoSlips.candidates(lower, languages).filter { c ->
            val k = TastaText.strip(c.word.lowercase())
            c.slips <= 1 && k != key && (k.length == key.length || k.length == key.length - 1 && c.slips == 0)
        }
        val best = same.firstOrNull() ?: return null
        // the lead counts over words as many slips away (a key tapped twice is no slip: aare -> are over care)
        val second = same.drop(1).firstOrNull { it.slips == best.slips }?.frequency ?: -1000
        // maybe a longer word is still being typed (sup -> super, dej -> deja)
        if (languages.any { l -> TastaCompletions.complete(l, key, 2).any { it.second >= best.frequency - TastaTune.rareTypedLead
                && TastaText.strip(it.first.lowercase()) != key } }) return null
        if (best.frequency < TastaTune.rareTypedFrequency || best.frequency - second < TastaTune.rareTypedLead
            || best.frequency - typedFrequency < TastaTune.rareTypedLead) return null
        return best.word
    }

    /** Tasta: index in [suggestions] of a candidate that beats the correction at 0 by [TastaTune.channelMargin] ([TastaChannel]), or -1 */
    private fun tastaBestCorrection(wordComposer: WordComposer, typed: String, suggestions: List<SuggestedWordInfo>, ngramContext: NgramContext): Int {
        if (!wordComposer.isComposingWord || wordComposer.isResumed || wordComposer.isBatchMode || wordComposer.hasDigits()) return -1
        val first = suggestions.firstOrNull() ?: return -1
        fun usable(s: SuggestedWordInfo) = !s.isEmoji && s.sourceDict.mDictType == Dictionary.TYPE_MAIN && s.score > 0 && ' ' !in s.word
            && !s.word.equals(typed, ignoreCase = true)
        if (!usable(first) || first.isKindOf(SuggestedWordInfo.KIND_WHITELIST) || first.isKindOf(SuggestedWordInfo.KIND_SHORTCUT)) return -1
        val typedKey = TastaChannel.key(typed)
        val firstKey = TastaChannel.key(first.word)
        if (typedKey.isEmpty() || firstKey == typedKey) return -1 // only diacritics, a hyphen or capitals: other rules decide
        if (TastaChannel.isScrambled(typedKey, firstKey)) return -1 // all the typed letters, in another order (tstaed: tasted)
        val languages = mDictionaryFacilitator.languages
        if (languages.isEmpty() || !languages.all { TastaPairs.isReady(it) }) return -1
        val previous = if (ngramContext.isNthPrevWordBeginningOfSentence(1)) null
            else ngramContext.getNthPrevWord(1)?.toString()?.takeIf { it.isNotEmpty() }
        fun score(i: Int): Float? = suggestions[i].let { TastaChannel.score(typed, it.word, it.score, i == 0,
            mDictionaryFacilitator.isLessLikelyLanguage(it.sourceDict.mLocale?.language ?: ""), languages, previous) }
        val firstScore = score(0) ?: return -1
        var best = -1
        var bestScore = firstScore + TastaTune.channelMargin
        for (i in 1 until minOf(suggestions.size, TastaTune.channelCandidates)) {
            if (!usable(suggestions[i])) continue
            // (nor to the typed letters with an accent or apostrophe added: maam: mama, not ma'am)
            val key = TastaChannel.key(suggestions[i].word)
            if (key == firstKey || key == typedKey) continue
            val s = score(i) ?: continue
            if (s > bestScore) { best = i; bestScore = s }
        }
        if (best > 0 && TastaTune.traceWords.isNotEmpty())
            TastaPerf.event("channel $typed: ${first.word} $firstScore -> ${suggestions[best].word} $bestScore")
        return best
    }

    /** the word [part] is without its diacritics (razboi: război), with a final a / ă after [previous] as [TastaFinalA] says; or null */
    private fun tastaPartAccents(part: String, languages: Set<String>, previous: String?): String? {
        if (part.length < 3 || part.any { it !in 'a'..'z' }) return null
        val word = languages.mapNotNull { TastaCompletions.exact(it, part) }.maxByOrNull { it.second }
            ?.takeIf { it.second >= TastaTune.hyphenPartAccentFrequency }?.first ?: return null
        if (word.last() != 'a' && word.last() != 'ă') return word
        val odds = TastaFinalA.logOdds(word, previous, null) ?: return word
        val other = word.dropLast(1) + if (odds > 0) 'ă' else 'a'
        return if (mDictionaryFacilitator.getMainDictFrequency(other) >= 0) other else word
    }

    /**
     * Tasta: a hyphenated word that is not in the dictionary, with a slip in one of its parts (gpod-looking ->
     * good-looking, ex-boyfreind -> ex-boyfriend, reveiw-ul -> review-ul): each unknown part is fixed on its own.
     * Romanian endings after a hyphen (review-ul, trip-urile) count as known parts.
     */
    private fun tastaHyphenParts(wordComposer: WordComposer, typed: String, suggestions: List<SuggestedWordInfo>, previous: String?): SuggestedWordInfo? {
        if (!TastaTune.hyphenParts) return null
        if (!wordComposer.isComposingWord || wordComposer.isResumed || wordComposer.isBatchMode || wordComposer.hasDigits()) return null
        if ('-' !in typed || typed.any { !it.isLetter() && it != '-' } || typed.drop(1).any { it.isUpperCase() }) return null
        val parts = typed.split('-')
        if (parts.size > 3 || parts.any { it.isEmpty() }) return null
        if (ExcludedWords.isKeptAsTyped(typed)) return null
        fun known(w: String) = mDictionaryFacilitator.getFrequencyByLanguage(w.lowercase()).isNotEmpty()
        if (known(typed)) return null
        val languages = tastaSlipLanguages(suggestions)
        var changed = false
        val romanian = TastaTune.hyphenPartAccents && !typesDiacritics() && mDictionaryFacilitator.preferredLocale?.language == "ro"
        val gerund = if (TastaTune.hyphenGerunds && romanian && parts.size == 2) tastaGerund(parts[0].lowercase(), parts[1]) else null
        val fixed = if (gerund != null) {
            changed = gerund != typed
            listOf(if (typed[0].isUpperCase()) gerund.replaceFirstChar { it.uppercaseChar() } else gerund)
        } else parts.mapIndexed { i, part ->
            val lower = part.lowercase()
            // a known part typed with a final "a" that the word before the compound wants with ă (o mașină albastra-inchis)
            if (romanian && previous != null && lower.length > 3 && lower.last() == 'a' && known(lower) && known(lower.dropLast(1) + "ă")
                    && (TastaFinalA.logOdds(lower, previous, null) ?: 0) > TastaTune.finalAMargin) {
                changed = true
                part.dropLast(1) + "ă"
            } else if (romanian && part == lower && known(lower) && mDictionaryFacilitator.getMainDictFrequency(lower) < 0
                    && tastaPartAccents(lower, setOf("ro"), previous) != null) {
                changed = true // known only as a name (caine-lup: Caine)
                tastaPartAccents(lower, setOf("ro"), previous)!!
            } else if (romanian && lower !in HYPHEN_ENDINGS && lower.last() != 'a' && tastaCommonAccents(lower) != null) {
                changed = true // a rare word next to a common one with diacritics (procurorul-sef: șef)
                tastaCommonAccents(lower)!!.let { w -> if (part[0].isUpperCase()) w.replaceFirstChar { it.uppercaseChar() } else w }
            } else if (known(lower) || i > 0 && lower in HYPHEN_ENDINGS) part
            else {
                val w = (if (TastaTune.hyphenPartAccents) tastaPartAccents(lower, languages, previous) else null)
                    ?: tastaSlipFix(lower, languages, minFrequency1 = TastaTune.hyphenPartFrequency) ?: return null
                changed = true
                if (part[0].isUpperCase()) w.replaceFirstChar { it.uppercaseChar() } else w
            }
        }
        if (!changed) return null
        val word = fixed.joinToString("-")
        suggestions.firstOrNull { it.word == word }?.let { return it }
        return SuggestedWordInfo(word, "", suggestions.firstOrNull()?.score ?: 0, SuggestedWordInfo.KIND_CORRECTION,
            suggestions.firstOrNull { it.sourceDict.mDictType == Dictionary.TYPE_MAIN }?.sourceDict ?: Dictionary.DICTIONARY_USER_TYPED,
            SuggestedWordInfo.NOT_AN_INDEX, SuggestedWordInfo.NOT_A_CONFIDENCE)
    }

    /** ținându-ți for tinandu + ti: a known gerund (ținând) + u + a pronoun, all with their diacritics; or null */
    private fun tastaGerund(verb: String, pronoun: String): String? {
        val p = GERUND_PRONOUNS[pronoun] ?: return null
        if (verb.length < 6 || !verb.endsWith("andu") && !verb.endsWith("indu")) return null
        val (gerund, _) = TastaCompletions.exact("ro", verb.dropLast(1)) ?: return null
        if (!gerund.endsWith("ând") && !gerund.endsWith("ind")) return null
        return gerund + "u-" + p
    }

    /** the Romanian word with the letters of [part] plus diacritics, when it is far more common than [part] in every language; or null */
    private fun tastaCommonAccents(part: String): String? {
        if (part.length < 3) return null
        val typed = mDictionaryFacilitator.getFrequencyByLanguage(part).values.maxOrNull() ?: return null
        val (word, frequency) = TastaCompletions.exact("ro", part) ?: return null
        return word.takeIf { it != part && it.last() != 'ă' && frequency >= typed + TastaTune.hyphenPartAccentLead }
    }

    /** Tasta: [typed] joins known words with hyphens (hard-working, screen-shot) */
    private fun tastaJoinsWords(typed: String): Boolean = typed.split('-').all { part ->
        part.length >= 3 && mDictionaryFacilitator.getFrequencyByLanguage(part.lowercase()).isNotEmpty()
    }

    private fun tastaDoubledLetter(wordComposer: WordComposer, typed: String, suggestions: List<SuggestedWordInfo>): SuggestedWordInfo? {
        if (!wordComposer.isComposingWord || wordComposer.isResumed || wordComposer.isBatchMode || wordComposer.hasDigits()) return null
        // a capital tapped twice before an apostrophe word (LLet's, II'd) is a double tap too
        val doubledCapitalApostrophe = TastaTune.doubledCapitalApostrophe && typed.length in 3..8 && typed[0].isUpperCase()
            && typed[0] == typed[1] && typed.any { it == '\'' || it == '\u2019' } && typed.all { it.isLetter() || it == '\'' || it == '\u2019' }
        if (!doubledCapitalApostrophe && (typed.length !in 2..TastaRank.DOUBLED_MAX_LENGTH || !typed.all { it.isLetter() })) return null
        if (ExcludedWords.isKeptAsTyped(typed)) return null
        fun frequency(w: String) = maxOf(mDictionaryFacilitator.getMainDictFrequency(w.lowercase()),
            mDictionaryFacilitator.getMainDictFrequency(w.lowercase().replaceFirstChar { it.uppercaseChar() }), mDictionaryFacilitator.getMainDictFrequency(w))
        val typedFrequency = frequency(typed)
        for (i in 1 until typed.length) {
            if (!typed[i].equals(typed[i - 1], ignoreCase = true)) continue
            if (doubledCapitalApostrophe && i != 1) continue
            val collapsed = typed.removeRange(i, i + 1)
            // the word without the doubled letter, or its forms with diacritics or a hyphen (MMiam -> Mi-am, saa -> să):
            // the most common one wins, the plain word on a tie
            var info: SuggestedWordInfo? = null
            var f = -1
            var exact = false
            for (s in suggestions) {
                if (s.isEmoji || s.isKindOf(SuggestedWordInfo.KIND_SHORTCUT)) continue
                val isExact = s.word.equals(collapsed, ignoreCase = true)
                if (!isExact && !TastaText.isDiacriticVariant(collapsed, s.word)) continue
                val sf = frequency(s.word)
                if (info == null || sf > f || sf == f && isExact && !exact) { info = s; f = sf; exact = isExact }
            }
            if (info == null) continue
            // a capital typed twice at the start (TTom) is a double tap, so rarer words count too
            val floor = if (!exact) TastaRank.DOUBLED_VARIANT_MIN_FREQUENCY
                else if (i == 1 && typed[0].isUpperCase()) TastaRank.DOUBLED_CAPITAL_MIN_FREQUENCY
                else TastaRank.DOUBLED_MIN_FREQUENCY
            if (f < floor || typedFrequency >= 0 && typedFrequency + TastaRank.DOUBLED_MARGIN > f) continue
            // the capital that was typed stays (DDe -> De); otherwise as typed (oo -> o)
            val base = if (exact) collapsed.lowercase() else info.word
            val word = if (typed[0].isUpperCase()) base.replaceFirstChar { it.uppercaseChar() } else base
            return info.copy(word = word)
        }
        return null
    }

    private fun tastaNearMiss(wordComposer: WordComposer, typed: String, suggestions: List<SuggestedWordInfo>, ngramContext: NgramContext): Int {
        if (!wordComposer.isComposingWord || wordComposer.isResumed || wordComposer.isBatchMode || wordComposer.hasDigits()) return -1
        if (typed.length < TastaRank.NEAR_MISS_MIN_LENGTH || typed.any { it == '\'' || it == '\u2019' || it == '-' }) return -1
        if (ExcludedWords.isKeptAsTyped(typed)) return -1
        val lower = typed.lowercase()
        fun frequency(w: String) = maxOf(mDictionaryFacilitator.getMainDictFrequency(w.lowercase()),
            mDictionaryFacilitator.getMainDictFrequency(w.lowercase().replaceFirstChar { it.uppercaseChar() }), mDictionaryFacilitator.getMainDictFrequency(w))
        if (frequency(lower) >= 0) return -1
        // a capital typed in the middle of a sentence is a name (Mennad); TTom is a double tap
        val doubledCapital = typed[0].isUpperCase() && typed[0].lowercaseChar() == typed[1].lowercaseChar()
        val capitalized = typed[0].isUpperCase() && !doubledCapital
        if (capitalized && !ngramContext.isBeginningOfSentenceContext) return -1
        val minFrequency = if (capitalized) TastaRank.NEAR_MISS_NAME_FREQUENCY else TastaRank.NEAR_MISS_FREQUENCY
        var best = -1
        var bestScore = 0f
        var second = -1f
        for ((i, info) in suggestions.withIndex()) {
            if (info.isEmoji || info.isKindOf(SuggestedWordInfo.KIND_SHORTCUT)) continue
            val w = info.word
            if (w.equals(typed, ignoreCase = true) || w.any { it == ' ' || it == '-' || it == '\'' || it == '\u2019' }) continue
            // a capitalized unknown word (sentence start) only becomes a common word, not another name (Yanni -> Yang)
            val f = if (capitalized) mDictionaryFacilitator.getMainDictFrequency(w.lowercase()) else frequency(w)
            if (TastaText.nearMissDistance(typed, w) > 1 || f < minFrequency) continue
            val s = BinaryDictionaryUtils.calcNormalizedScore(typed, w, info.score)
            if (best < 0 || s > bestScore) { second = if (best < 0) -1f else bestScore; bestScore = s; best = i }
            else if (s > second) second = s
        }
        // two close candidates (anglers / antlers): leave it to the user
        if (best < 0 || second >= 0 && second * TastaRank.NEAR_MISS_RATIO > bestScore) return -1
        // at the start of a sentence an unknown word may be a name: the decoder must also like the word (Habr -> Habar)
        if (capitalized && bestScore < TastaRank.NEAR_MISS_NAME_SCORE) return -1
        return best
    }

    /**
     * Tasta: index of the only real candidate for an unknown [typed] word: the decoder's best word, with every
     * candidate that is not the same word (diacritics and hyphens aside: schimba / schimbă) scored far lower; -1 if none.
     */
    private fun tastaSoleCandidate(wordComposer: WordComposer, typed: String, suggestions: List<SuggestedWordInfo>, ngramContext: NgramContext): Int {
        if (!TastaTune.soleCandidate || !wordComposer.isComposingWord || wordComposer.isResumed || wordComposer.isBatchMode
            || wordComposer.hasDigits()) return -1
        if (typed.length < TastaTune.soleCandidateMinLength || !typed.all { it.isLetter() }) return -1
        if (ExcludedWords.isKeptAsTyped(typed)) return -1
        val lower = typed.lowercase()
        if (maxOf(mDictionaryFacilitator.getMainDictFrequency(lower), mDictionaryFacilitator.getMainDictFrequency(typed)) >= 0) return -1
        // a capital in the middle of a sentence is a name
        if (typed[0].isUpperCase() && !ngramContext.isBeginningOfSentenceContext) return -1
        // only diacritics added (studenta -> studentă / studenta): the final a / ă rules decide
        if (suggestions.any { !it.isEmoji && TastaText.isDiacriticVariant(typed, it.word) }) return -1
        var best = -1
        for ((i, info) in suggestions.withIndex()) {
            if (info.isEmoji || info.isKindOf(SuggestedWordInfo.KIND_SHORTCUT) || ' ' in info.word || info.word.equals(typed, ignoreCase = true)) continue
            if (best < 0 || info.score > suggestions[best].score) best = i
        }
        if (best < 0) return -1
        val top = suggestions[best]
        // a low score is still clear when everything else is far lower (correceetd: corrected -58719, the rest -327921):
        // lowercase only, and not hopelessly low (scrambled letters: cilcyc -> cioc-cioc -227991)
        val lowClear = top.score < TastaTune.soleCandidateScore && TastaTune.soleCandidateGap > 0
            && top.score >= TastaTune.soleCandidateLowScore && typed.none { it.isUpperCase() } && top.word.all { it.isLetter() }
        if (top.score < TastaTune.soleCandidateScore && !lowClear) return -1
        // lowercase typing does not become a name (opprti -> Oporto)
        if (typed.none { it.isUpperCase() } && top.word.first().isUpperCase()) return -1
        val key = TastaText.strip(top.word).replace("-", "")
        val limit = if (lowClear) (top.score - TastaTune.soleCandidateGap).toFloat() else top.score * TastaTune.soleCandidateRatio
        for (info in suggestions) {
            if (info.isEmoji || info.isKindOf(SuggestedWordInfo.KIND_SHORTCUT) || info === top || info.word.equals(typed, ignoreCase = true)) continue
            if (TastaText.strip(info.word).replace("-", "") == key) continue
            if (info.score > limit) return -1
        }
        return best
    }

    /**
     * Tasta: [typed] is not a word, and its letters make a common word in another order (TastaAnagrams); [current] is
     * the autocorrection so far (null: none). Returns the word, capitalized like [typed], or null.
     */
    private fun tastaAnagram(wordComposer: WordComposer, typed: String, current: String?): String? =
        tastaAnagramOrLost(wordComposer, typed, current).takeIf { it !== ANAGRAM_LOST }

    /** [tastaAnagram], or [ANAGRAM_LOST] when an anagram was found but [current], one slip away, is far more common */
    private fun tastaAnagramOrLost(wordComposer: WordComposer, typed: String, current: String?): String? {
        if (!TastaTune.anagrams || !wordComposer.isComposingWord || wordComposer.isResumed || wordComposer.isBatchMode
            || wordComposer.hasDigits()) return null
        if (typed.length < 4 || !typed.all { it.isLetter() } || typed.drop(1).any { it.isUpperCase() }
            || ExcludedWords.isKeptAsTyped(typed)) return null
        if (maxOf(mDictionaryFacilitator.getMainDictFrequency(typed.lowercase()), mDictionaryFacilitator.getMainDictFrequency(typed)) >= 0) return null
        val languages = mDictionaryFacilitator.getLanguages()
        languages.forEach { TastaAnagrams.prepare(it); TastaPairs.prepare(it) }
        val found = TastaAnagrams.lookup(languages, typed) ?: return null
        // longer words: fewer real words share the letters, so a rarer word is still a safe pick (asipomstun -> assumption)
        val minCount = when { typed.length <= 5 -> TastaTune.anagramMinCount; typed.length == 6 -> TastaTune.anagramMinCount6
            else -> TastaTune.anagramMinCountLong }
        if (found.count < minCount || found.count < TastaTune.anagramRatio * found.second) return null
        if (found.word.equals(typed, ignoreCase = true) || mDictionaryFacilitator.getMainDictFrequency(found.word) < 0) return null
        if (current != null) {
            if (current.equals(found.word, ignoreCase = true)) return null
            // the decoder already put the same letters in order (daliect -> dialect)
            if (TastaAnagrams.key(current) == TastaAnagrams.key(typed)) return null
            // one slip from the decoder's word (knnow -> know, wste -> este): only a far more common word wins (foater -> foarte)
            if (TastaText.nearMissDistance(typed, current) <= 1) {
                val currentCount = languages.maxOf { TastaPairs.count(it, current) }
                if (found.count < TastaTune.anagramOverNear * maxOf(currentCount, 1L)) return ANAGRAM_LOST
            }
        }
        return if (typed[0].isUpperCase()) found.word.replaceFirstChar { it.uppercaseChar() } else found.word
    }

    /**
     * Tasta: [typed] is a main dictionary word, but rare (below rareValidFrequency) and not even in the subtitle
     * word tables, while a word one slip away (not just diacritics) is counted there at least rareValidCount times.
     * Returns that word's index in [suggestions], or -1.
     */
    private fun tastaRareValidWord(wordComposer: WordComposer, typed: String, suggestions: List<SuggestedWordInfo>, ngramContext: NgramContext): Int {
        if (!TastaTune.rareValid || !wordComposer.isComposingWord || wordComposer.isResumed || wordComposer.isBatchMode
            || wordComposer.hasDigits()) return -1
        if (typed.length < 2 || !typed.all { it.isLetter() } || ExcludedWords.isKeptAsTyped(typed)) return -1
        if (typed[0].isUpperCase() && !ngramContext.isBeginningOfSentenceContext) return -1 // a name
        if (typed.drop(1).any { it.isUpperCase() }) return -1
        val lower = typed.lowercase()
        val frequency = maxOf(mDictionaryFacilitator.getMainDictFrequency(lower), mDictionaryFacilitator.getMainDictFrequency(typed))
        if (frequency < 0 || frequency >= TastaTune.rareValidFrequency) return -1
        val languages = mDictionaryFacilitator.getLanguages()
        languages.forEach { TastaPairs.prepare(it) }
        if (languages.isEmpty() || languages.any { !TastaPairs.isReady(it) }) return -1
        if (languages.any { TastaPairs.count(it, lower) > 0 }) return -1
        // the slip stays in the typed word's language (bated: English, not Romanian bate); a word of both languages
        // takes the sentence's (strate in a Romanian sentence: not English state)
        val own = mDictionaryFacilitator.getFrequencyByLanguage(lower).keys.filter { it in languages }
        val preferred = mDictionaryFacilitator.preferredLocale?.language
        val language = own.singleOrNull() ?: preferred?.takeIf { it in own } ?: return -1
        fun pick(language: String): Int {
            var best = -1
            var bestCount = 0L
            for ((i, info) in suggestions.withIndex()) {
                val w = info.word
                if (info.isEmoji || info.isKindOf(SuggestedWordInfo.KIND_SHORTCUT) || info.sourceDict.mDictType != Dictionary.TYPE_MAIN
                    || w.equals(typed, ignoreCase = true) || !w.all { it.isLetter() } || w[0].isUpperCase() != typed[0].isUpperCase()
                    || TastaText.isDiacriticVariant(typed, w) || TastaText.nearMissDistance(typed, w) > 1) continue
                // a word mostly of another language would switch the sentence there
                if (TastaPairs.mainLanguage(languages, w) != language) continue
                val count = TastaPairs.count(language, w)
                if (count > bestCount) { bestCount = count; best = i }
            }
            return if (bestCount >= TastaTune.rareValidCount) best else -1
        }
        val own1 = pick(language)
        // a rare word only the other language has, and no fix in it: the language being typed (She ued to: used)
        // (and the word before is of that language too: what can ail thee stays, not al)
        if (own1 < 0 && TastaTune.rareValidPreferred && preferred != null && preferred != language && preferred !in own) {
            val previous = if (ngramContext.isNthPrevWordBeginningOfSentence(1)) null
                else ngramContext.getNthPrevWord(1)?.toString()?.lowercase()?.takeIf { it.isNotEmpty() }
            if (previous != null && TastaPairs.mainLanguage(languages, previous) == preferred) return pick(preferred)
        }
        return own1
    }

    // Retrieves suggestions for the batch input
    // and calls the callback function with the suggestions.
    private fun getSuggestedWordsForBatchInput(
        wordComposer: WordComposer,
        ngramContext: NgramContext, keyboard: Keyboard,
        settingsValuesForSuggestion: SettingsValuesForSuggestion,
        inputStyle: InputStyle, isCorrectionEnabled: Boolean, sequenceNumber: Int
    ): SuggestedWords {
        val suggestionResults = if (!JniUtils.sHaveGestureLib) {
            // Tasta: open glide decoder; the built-in native library can't decode gestures
            helium314.keyboard.latin.tasta.glide.TastaGlide.suggest(
                wordComposer.composedDataSnapshot.mInputPointers, ngramContext, keyboard,
                mDictionaryFacilitator.locales, mDictionaryFacilitator.preferredLocale,
                getNextWordSuggestions(ngramContext, keyboard, inputStyle, settingsValuesForSuggestion)
            )
        } else mDictionaryFacilitator.getSuggestionResults(
            wordComposer.composedDataSnapshot, ngramContext, keyboard,
            settingsValuesForSuggestion, SESSION_ID_GESTURE, inputStyle
        )

        // For transforming words that don't come from a dictionary, because it's our best bet
        val locale = mDictionaryFacilitator.mainLocale
        val capsMode = getCapsModeForGesture(wordComposer, keyboard)
        val suggestionsContainer = ArrayList(suggestionResults)
        replaceSingleLetterFirstSuggestion(suggestionsContainer)

        val rejected: SuggestedWordInfo?
        if (SHOULD_REMOVE_PREVIOUSLY_REJECTED_SUGGESTION && suggestionsContainer.size > 1 && TextUtils.equals(
                suggestionsContainer[0].word,
                wordComposer.rejectedBatchModeSuggestion
            )
        ) {
            rejected = suggestionsContainer.removeAt(0)
            suggestionsContainer.add(1, rejected)
        } else {
            rejected = null
        }
        // unchanged first suggestion, but considering adjusted order
        // we try to suppress emojis, because they will be moved to a later position if possible
        val pseudoTypedWord = suggestionsContainer.firstOrNull { !it.isEmoji } ?: suggestionsContainer.firstOrNull()

        // order is important, because capitalize may result in duplicate suggestions (e.g. frank and Frank),
        // which we want to remove before making the first 2 suggestions non-emoji
        capitalizeAndAddTrailingSingleQuotes(suggestionsContainer, capsMode, 0, locale)
        SuggestedWordInfo.removeDupsAndTypedWord(null, suggestionsContainer)
        makeFirstTwoSuggestionsNonEmoji(suggestionsContainer)

        // For some reason some suggestions with MIN_VALUE are making their way here.
        // TODO: Find a more robust way to detect distracters.
        for (i in suggestionsContainer.indices.reversed()) {
            if (suggestionsContainer[i].score < SUPPRESS_SUGGEST_THRESHOLD) {
                suggestionsContainer.removeAt(i)
            }
        }

        val capitalizedTypedWord = capitalize(wordComposer.typedWord, capsMode, locale)
        val addCapitalizedSuggestion = capitalizedTypedWord != wordComposer.typedWord && suggestionsContainer.drop(1).none { it.word == capitalizedTypedWord }
        if (addCapitalizedSuggestion) {
            suggestionsContainer.add(min(1, suggestionsContainer.size),
                SuggestedWordInfo(capitalizedTypedWord, "", 0, SuggestedWordInfo.KIND_TYPED,
                    Dictionary.DICTIONARY_USER_TYPED, SuggestedWordInfo.NOT_AN_INDEX, SuggestedWordInfo.NOT_A_CONFIDENCE)
            )
        }

        useDefaultEmojiSkinTone(suggestionsContainer)

        // In the batch input mode, the most relevant suggested word should act as a "typed word"
        // (typedWordValid=true), not as an "auto correct word" (willAutoCorrect=false).
        // Exception is when using shift to change capitalization of suggestions.
        // Note that because this method is never used to get predictions, there is no need to
        // modify inputType such in getSuggestedWordsForNonBatchInput.
        val pseudoTypedWordInfo = preferNextWordSuggestion(
            pseudoTypedWord, suggestionsContainer,
            getNextWordSuggestions(ngramContext, keyboard, inputStyle, settingsValuesForSuggestion), rejected
        )
        val suggestionsList = if (SuggestionStripView.DEBUG_SUGGESTIONS && suggestionsContainer.isNotEmpty()) {
            getSuggestionsInfoListWithDebugInfo(suggestionResults.first().word, suggestionsContainer)
        } else {
            suggestionsContainer
        }

        if (useBackgroundGathering && inputStyle == InputStyle.TAIL_BATCH) {
            val wordData = WordData(null, suggestionResults, wordComposer.composedDataSnapshot,
                ngramContext, keyboard, inputStyle, false, pseudoTypedWordInfo)
            BackgroundGatheringCache.addWord(wordData)
        }

        val autocorrectCapitalization = addCapitalizedSuggestion && Settings.getValues().mAutoCorrectCapitalizedSuggestion && isCorrectionEnabled && !wordComposer.isCursorFrontOrMiddleOfComposingWord
        return SuggestedWords(suggestionsList, suggestionResults.rawSuggestions, pseudoTypedWordInfo, true,
            autocorrectCapitalization, false, inputStyle, sequenceNumber)
    }

    private fun useDefaultEmojiSkinTone(suggestionsList: ArrayList<SuggestedWordInfo>) {
        for (i in suggestionsList.indices) {
            suggestionsList[i] = useDefaultEmojiSkinTone(suggestionsList[i])
        }
    }

    /** get suggestions based on the current ngram context, with an empty typed word (that's what next word suggestions do)  */
    private fun getNextWordSuggestions(ngramContext: NgramContext, keyboard: Keyboard, inputStyle: InputStyle,
                                       settingsValuesForSuggestion: SettingsValuesForSuggestion): SuggestionResults {
        val cachedResults = nextWordSuggestionsCache[ngramContext]
        if (cachedResults != null) return cachedResults
        // Tasta: the word lists only pair two words, so the decoder's next words depend on the last word alone. After
        // the most common words (la, și, să, în: thousands of pairs) the decoder takes long enough that the strip
        // missed the update and kept the typing suggestions (la, lă, LA). Reuse the result for the same last word.
        val wordKey = if (!TastaTune.predictionWordCache || ngramContext.isNthPrevWordBeginningOfSentence(1)) null
            else ngramContext.getNthPrevWord(1)?.toString()?.takeIf { it.isNotEmpty() }
        val now = android.os.SystemClock.elapsedRealtime()
        if (wordKey != null) synchronized(lastWordPredictions) {
            lastWordPredictions[wordKey]?.let { (time, results) ->
                if (now - time < TastaTune.predictionWordCacheMs) { nextWordSuggestionsCache[ngramContext] = results; return results }
            }
        }
        val newResults = mDictionaryFacilitator.getSuggestionResults(ComposedData(InputPointers(1),
            false, ""), ngramContext, keyboard, settingsValuesForSuggestion, SESSION_ID_TYPING, inputStyle)
        nextWordSuggestionsCache[ngramContext] = newResults
        if (wordKey != null) synchronized(lastWordPredictions) { lastWordPredictions[wordKey] = now to newResults }
        return newResults
    }

    companion object {
        private val TAG: String = Suggest::class.java.simpleName
        /** Tasta: [tastaAnagramOrLost]'s marker (compared by identity) */
        private val ANAGRAM_LOST = String(charArrayOf('\u0000'))
        /** Tasta: how much more frequent (0-255 scale) a diacritic spelling must be to replace the typed one */
        private const val DIACRITIC_FREQUENCY_MARGIN = 15
        /** Tasta: Romanian endings written after a hyphen on foreign words (review-ul, trip-urile, email-ului) */
        private val HYPHEN_ENDINGS = setOf("ul", "ului", "uri", "urile", "urilor", "le", "lui", "lor", "ii", "iul", "ilor", "a", "o")
        /** how long a typed diacritic counts as "this person types diacritics" */
        private const val TYPES_DIACRITICS_MS = 30 * 60 * 1000L
        /** this many words with typed accents show a person who types them; one can be a key held too long */
        private const val TYPES_DIACRITICS_WORDS = 3
        /** when the last words with typed accents were started, oldest first (0: none) */
        private val accentedWordsAt = LongArray(TYPES_DIACRITICS_WORDS)
        private var accentedWord = ""

        /** [typed]: the word being typed, seen again after every letter: counted once */
        private fun noteAccents(typed: String) = synchronized(accentedWordsAt) {
            val word = typed.lowercase()
            if (word == TastaText.strip(typed)) {
                if (!accentedWord.startsWith(word)) accentedWord = ""
                return@synchronized
            }
            if (accentedWord.isEmpty() || !word.startsWith(accentedWord) && !accentedWord.startsWith(word)) {
                accentedWordsAt.copyInto(accentedWordsAt, 0, 1)
                accentedWordsAt[TYPES_DIACRITICS_WORDS - 1] = System.currentTimeMillis()
            }
            accentedWord = word
        }
        /** Tasta: the one-letter words offered as next words (other single letters in the word lists are pieces) */
        private val ONE_LETTER_WORDS = setOf("a", "o", "e", "i")
        /** Tasta: the letters a plain letter can stand for when typed without diacritics */
        private val OTHER_READINGS = mapOf('a' to "aăâ", 'i' to "iî", 's' to "sș", 't' to "tț")
        /** Tasta: the most common next words after a name, per language (pooled pair counts of 20 common names) */
        /** Tasta: the words subtitle lines start with most often, per language (count_starts.py) */
        /** the pronouns a Romanian gerund takes after "u-", as typed without diacritics */
        private val GERUND_PRONOUNS = mapOf("mi" to "mi", "ti" to "ți", "si" to "și", "se" to "se", "l" to "l", "i" to "i", "le" to "le",
            "ne" to "ne", "va" to "vă", "ma" to "mă", "te" to "te", "ni" to "ni", "vi" to "vi", "li" to "li")
        /** the 3 words lines start with most often and their share of all lines (assets/starts) */
        private val SENTENCE_STARTS = mapOf("en" to listOf("I" to 0.0892, "You" to 0.0470, "What" to 0.0278),
            "ro" to listOf("Nu" to 0.0728, "Ce" to 0.0287, "Da" to 0.0237))
        private val AFTER_NAME = mapOf("en" to listOf("and", "is", "was"), "ro" to listOf("nu", "și", "a"))
        /** Tasta: the user typed [TYPES_DIACRITICS_WORDS] words with accents in the last 30 minutes */
        @JvmStatic fun typesDiacritics() = synchronized(accentedWordsAt) { System.currentTimeMillis() - accentedWordsAt[0] < TYPES_DIACRITICS_MS }

        // Session id for {@link #getSuggestedWords(WordComposer,String,ProximityInfo,boolean,int)}.
        // We are sharing the same ID between typing and gesture to save RAM footprint.
        const val SESSION_ID_TYPING = 0
        const val SESSION_ID_GESTURE = 0

        // Close to -2**31
        private const val SUPPRESS_SUGGEST_THRESHOLD = -2000000000

        private const val MAXIMUM_AUTO_CORRECT_LENGTH_FOR_GERMAN = 12
        // TODO: should we add Finnish here?
        private val sLanguageToMaximumAutoCorrectionWithSpaceLength = hashMapOf(Locale.GERMAN.language to MAXIMUM_AUTO_CORRECT_LENGTH_FOR_GERMAN)

        private fun capitalizeAndAddTrailingSingleQuotes(
            suggestions: ArrayList<SuggestedWordInfo>, capsMode: CapsMode, trailingSingleQuotesCount: Int, defaultLocale: Locale
        ) {
            val suggestionsCount = suggestions.size
            if (capsMode != CapsMode.OFF || 0 != trailingSingleQuotesCount) {
                for (i in 0 until suggestionsCount) {
                    val wordInfo = suggestions[i]
                    val wordLocale = wordInfo.sourceDict.mLocale
                    val transformedWordInfo = capitalizeAndAddTrailingSingleQuotes(
                        wordInfo, wordLocale ?: defaultLocale, capsMode, trailingSingleQuotesCount
                    )
                    suggestions[i] = transformedWordInfo
                }
            }
        }

        private fun capitalizeAndAddTrailingSingleQuotes(
            wordInfo: SuggestedWordInfo, locale: Locale, capsMode: CapsMode, trailingSingleQuotesCount: Int
        ): SuggestedWordInfo {
            var capitalizedWord = capitalize(wordInfo.word, capsMode, locale)
            // Appending quotes is here to help people quote words. However, it's not helpful
            // when they type words with quotes toward the end like "it's" or "didn't", where
            // it's more likely the user missed the last character (or didn't type it yet).
            val quotesToAppend = trailingSingleQuotesCount - if (wordInfo.word.contains('\'')) 1 else 0
            repeat(max(0, quotesToAppend)) { capitalizedWord += '\'' }
            return wordInfo.copy(word = capitalizedWord)
        }

        private fun getSuggestionsInfoListWithDebugInfo(
            typedWord: String, suggestions: ArrayList<SuggestedWordInfo>
        ): ArrayList<SuggestedWordInfo> {
            val suggestionsSize = suggestions.size
            val suggestionsList = ArrayList<SuggestedWordInfo>(suggestionsSize)
            for (cur in suggestions) {
                addDebugInfo(cur, typedWord)
                suggestionsList.add(cur)
            }
            return suggestionsList
        }

        @JvmStatic
        fun addDebugInfo(wordInfo: SuggestedWordInfo?, typedWord: String) {
            if (!SuggestionStripView.DEBUG_SUGGESTIONS)
                return
            val normalizedScore = BinaryDictionaryUtils.calcNormalizedScore(typedWord, wordInfo.toString(), wordInfo!!.score)
            val scoreInfoString: String
            val dict = wordInfo.sourceDict.mDictType + ":" + wordInfo.sourceDict.mLocale
            scoreInfoString = if (normalizedScore > 0) {
                String.format(Locale.ROOT, "%d (%4.2f), %s", wordInfo.score, normalizedScore, dict)
            } else {
                String.format(Locale.ROOT, "%d, %s", wordInfo.score, dict)
            }
            wordInfo.debugString = scoreInfoString
        }

        @JvmStatic
        fun useDefaultEmojiSkinTone(suggestion: SuggestedWordInfo): SuggestedWordInfo {
            val defaultVersion = getEmojiDefaultVersion(suggestion.word)
            if (defaultVersion == suggestion.word) {
                return suggestion
            }

            return suggestion.copy(word = defaultVersion)
        }

        /**
         * Computes whether this suggestion should be blocked or not in this language
         *
         * This function implements a filter that avoids auto-correcting to suggestions that contain
         * spaces that are above a certain language-dependent character limit. In languages like German
         * where it's possible to concatenate many words, it often happens our dictionary does not
         * have the longer words. In this case, we offer a lot of unhelpful suggestions that contain
         * one or several spaces. Ideally we should understand what the user wants and display useful
         * suggestions by improving the dictionary and possibly having some specific logic. Until
         * that's possible we should avoid displaying unhelpful suggestions. But it's hard to tell
         * whether a suggestion is useful or not. So at least for the time being we block
         * auto-correction when the suggestion is long and contains a space, which should avoid the
         * worst damage.
         * This function is implementing that filter. If the language enforces no such limit, then it
         * always returns true. If the suggestion contains no space, it also returns true. Otherwise,
         * it checks the length against the language-specific limit.
         *
         * @param info the suggestion info
         * @return whether it's fine to auto-correct to this.
         */
        private fun isAllowedByAutoCorrectionWithSpaceFilter(info: SuggestedWordInfo): Boolean {
            val locale = info.sourceDict.mLocale ?: return true
            val maximumLengthForThisLanguage = sLanguageToMaximumAutoCorrectionWithSpaceLength[locale.language]
                ?: return true // This language does not enforce a maximum length to auto-correction
            return (info.word.length <= maximumLengthForThisLanguage
                    || -1 == info.word.indexOf(Constants.CODE_SPACE.toChar()))
        }

        /** returns CapsMode.MANUAL, CapsMode.MANUAL_LOCKED, or CAPS_MODE_OFF */
        private fun getCapsModeForTyping(wordComposer: WordComposer, keyboard: Keyboard): CapsMode {
            val capsMode = keyboard.mId.element.capsMode
            if (capsMode == CapsMode.MANUAL || capsMode == CapsMode.MANUAL_LOCKED)
                return capsMode
            // we have some auto-mode which we ignore
            // instead we determine mode from the typed word (that's how it was done for a long time, todo: maybe adjust if necessary?)
            if (wordComposer.isAllUpperCase && !wordComposer.isResumed) return CapsMode.MANUAL_LOCKED
            if (wordComposer.isOrWillBeOnlyFirstCharCapitalized) return CapsMode.MANUAL
            return CapsMode.OFF
        }

        /** returns CapsMode.MANUAL, CapsMode.MANUAL_LOCKED, or CAPS_MODE_OFF */
        // maybe could check the details in differences to getCapsModeForTyping and unify?
        private fun getCapsModeForGesture(wordComposer: WordComposer, keyboard: Keyboard): CapsMode {
            val capsMode = keyboard.mId.element.capsMode
            if (capsMode == CapsMode.MANUAL || capsMode == CapsMode.MANUAL_LOCKED)
                return capsMode
            if (wordComposer.isAllUpperCase) return CapsMode.MANUAL_LOCKED
            if (wordComposer.wasShiftedNoLock()) return CapsMode.MANUAL
            return CapsMode.OFF
        }

        private fun capitalize(word: String, capsMode: CapsMode, locale: Locale) = when (capsMode) {
            CapsMode.MANUAL_LOCKED -> word.uppercase(locale)
            CapsMode.MANUAL -> StringUtils.capitalizeFirstCodePoint(word, locale)
            else -> word
        }

        private fun makeFirstTwoSuggestionsNonEmoji(words: MutableList<SuggestedWordInfo>) {
            for (i in 0..1) {
                if (words.size > 2 && words[i].isEmoji) {
                    val relativeIndex = words.subList(2, words.size).indexOfFirst { !it.isEmoji }
                    if (relativeIndex < 0) break
                    val firstNonEmojiIndex = relativeIndex + 2
                    if (firstNonEmojiIndex > i) {
                        words.add(i, words.removeAt(firstNonEmojiIndex))
                    }
                }
            }
        }

        /** reduces score of the first suggestion if next one is close and has more than a single letter */
        private fun replaceSingleLetterFirstSuggestion(suggestionResults: MutableList<SuggestedWordInfo>) {
            if (suggestionResults.size < 2 || suggestionResults.first().word.length != 1) return
            // suppress single letter suggestions if next suggestion is close and has more than one letter
            val first = suggestionResults[0]
            val second = suggestionResults[1]
            if (second.word.length > 1 && second.score > 0.94 * first.score) {
                suggestionResults.remove(first) // remove and re-add with lower score
                val modifiedFirst = first.copy(word = first.word, score = (first.score * 0.93).toInt())
                val insertIndex = suggestionResults.indexOfFirst { it.score < modifiedFirst.score }
                if (insertIndex == -1) suggestionResults.add(modifiedFirst)
                else suggestionResults.add(insertIndex, modifiedFirst)

                if (DebugFlags.DEBUG_ENABLED)
                    Log.d(TAG, "reduced score of ${first.word} from ${first.score}, new first: ${suggestionResults.first().word} (${suggestionResults.first().score})")
            }
        }

        /** returns new pseudoTypedWordInfo, puts it in suggestionsContainer, modifies nextWordSuggestions */
        private fun preferNextWordSuggestion(
            pseudoTypedWordInfo: SuggestedWordInfo?,
            suggestionsContainer: ArrayList<SuggestedWordInfo>,
            nextWordSuggestions: SuggestionResults, rejected: SuggestedWordInfo?
        ): SuggestedWordInfo? {
            if (pseudoTypedWordInfo == null || !Settings.getValues().mUsePersonalizedDicts
                || pseudoTypedWordInfo.sourceDict.mDictType != Dictionary.TYPE_MAIN || suggestionsContainer.size < 2
            ) return pseudoTypedWordInfo
            val goodNextSuggestions = nextWordSuggestions.filter { it.score >= 170 } // we only want reasonably often typed words, value may require tuning
            if (goodNextSuggestions.isEmpty()) return pseudoTypedWordInfo

            // for each suggestion, check whether the word was already typed in this ngram context (i.e. is nextWordSuggestion)
            for (suggestion in suggestionsContainer) {
                if (suggestion.score < pseudoTypedWordInfo.score * 0.93) break // we only want reasonably good suggestions, value may require tuning
                if (suggestion === rejected) continue  // ignore rejected suggestions
                for (nextWordSuggestion in goodNextSuggestions) {
                    if (nextWordSuggestion.word != suggestion.word) continue
                    // if we have a high scoring suggestion in next word suggestions, take it (because it's expected that user might want to type it again)
                    suggestionsContainer.remove(suggestion)
                    suggestionsContainer.add(0, suggestion)
                    if (DebugFlags.DEBUG_ENABLED)
                        Log.d(TAG, "replaced batch word $pseudoTypedWordInfo with $suggestion")
                    return suggestion
                }
            }
            return pseudoTypedWordInfo
        }
    }
}
