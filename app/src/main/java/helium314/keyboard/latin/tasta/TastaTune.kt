// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.latin.tasta

/**
 * Tuning values for Tasta's suggestion rules, in one place. The defaults are what ships; the debug
 * typing benchmark can change them at run time ([set]) to compare variants without a rebuild.
 */
object TastaTune {
    /** multilingual typing: how much a language that is not being used right now is held back (HeliBoard: 0.15;
     *  Tasta: 0.05, people switch between Romanian and English inside a sentence) */
    @JvmField var localeStep = 0.05f

    /** the same for next-word predictions (nothing typed yet): held back more, or very common words of the
     *  other language (the, to, of) push out the word pairs of the language being typed (nu -> știu, mai) */
    @JvmField var predictionStep = 0.3f
    /** next words: no pieces of English words (we -> re, why -> don't for don); words of the language the last word
     *  belongs to first, when its pair counts make it this much likelier (ln) than in the other language */
    @JvmField var predictionFragments = true
    @JvmField var predictionFragmentMax = 100
    @JvmField var predictionLanguage = true
    @JvmField var predictionLanguageMargin = 1.5f
    @JvmField var predictionLanguagePrior = 1f
    /** "word, |": predict from the word before the comma (HeliBoard: no context, empty strip) */
    @JvmField var predictAfterComma = true
    /** after a name the dictionary does not know (Layla |): offer what names are usually followed by */
    @JvmField var predictionsAfterName = true
    /** at the start of a sentence, offer the words sentences start with most often */
    @JvmField var sentenceStartPredictions = true
    /** completions after a word: a language that hardly knows the previous word counts up to this much (ln) less; 0 off */
    @JvmField var completionLanguageCap = 2f

    /** completions (the word being typed, finished) shown while typing: how many slots they may take (0: off),
     *  from how many typed letters, and how common the word must be */
    @JvmField var completionSlots = 2
    @JvmField var completionMinLetters = 1
    @JvmField var completionMinFrequency = 80
    /** a completion that is not a word of the language being typed counts as this much less common */
    @JvmField var completionOtherLanguagePenalty = 40
    /** a look-alike of the typed word keeps its slot before a completion unless the completion is this much more common */
    @JvmField var completionCorrectionBonus = -80
    /** the same after 3 letters, and after 4 or more: a whole typed word makes a look-alike the likelier meaning */
    @JvmField var completionCorrectionBonus3 = -40
    @JvmField var completionCorrectionBonus4 = 0
    /** words taken per language from the whole-dictionary prefix index (TastaCompletions), 0: off */
    @JvmField var completionFromIndex = 8
    /** after a word: a completion with a stored word pair counts this much more common, one without this much less */
    @JvmField var completionPairBonus = 80
    @JvmField var completionNoPairPenalty = 0
    /** after two words, put the words the last two predict first (TastaNextWords) */
    @JvmField var nextWordsAfterTwo = true
    /** completions: a word the last two words predict counts as a word pair of this frequency (+ score / 20) */
    @JvmField var completionFromTable = true
    @JvmField var completionTableBase = 200
    /** final a / ă (TastaFinalA): weights of the previous word, its exact pair, sentence start, and the next word */
    @JvmField var finalA = true
    @JvmField var finalALeft = 1f
    @JvmField var finalALeftWithNext = 0.5f
    @JvmField var finalAPair = 2f
    @JvmField var finalABos = -1f
    @JvmField var finalARight = 2f
    /** at the end of a sentence (. ! ?): weight of how much more often each form ends one (pe stradă., la poză.) */
    @JvmField var finalAEnd = 2f
    @JvmField var finalAAtEnd = true
    /** how sure (log odds x 100) the model must be to change what is there */
    @JvmField var finalAMargin = 50
    /** the same, to change the previous word once the next one is typed (TastaPrevFix) */
    @JvmField var finalAFixMargin = 100
    /** unknown words two slips from a common word (TastaTwoSlips): minimum frequency and lead over the next candidate */
    @JvmField var twoSlips = true
    @JvmField var twoSlipsFrequency1 = 120
    @JvmField var twoSlipsMargin1 = 40
    @JvmField var twoSlipsFrequency2 = 100
    @JvmField var twoSlipsMargin2 = 20
    /** the lead is counted over other words, not over the best word's own forms (password / passwords) */
    @JvmField var twoSlipsInflections = true
    /** lead a swap fix needs over a rival that is not a swap (aws -> was over as) */
    @JvmField var twoSlipsSwapMargin = 10
    /** two-slip ties broken by the previous word: words within this frequency range of the top, a lead of this ln odds */
    @JvmField var twoSlipsContext = true
    @JvmField var twoSlipsContextRange = 60
    @JvmField var twoSlipsContextLead = 1.4
    /** a swapped-letter correction that never follows the previous word gives way to a one-slip rival that does
     *  (Te ro -> rog, not or): rival pair count at least Min and Ratio times the swap's, decoder score at least Score of it */
    @JvmField var swapContext = true
    @JvmField var swapContextMin = 100
    @JvmField var swapContextRatio = 5
    @JvmField var swapContextScore = 0.5f
    /** the same for any correction that never followed the previous word (pair count 0) */
    @JvmField var contextRival = true
    /** old Romanian spellings (cînd, sînt) are never offered when the modern one is at most this much rarer */
    @JvmField var dropOldSpellings = true
    @JvmField var oldSpellingMargin = 20
    /** an unknown word of this many letters or more goes to the decoder's best word when every other candidate scores
     *  at most Ratio of it and the best scores at least Score (svimba -> schimba) */
    @JvmField var soleCandidate = true
    @JvmField var soleCandidateMinLength = 5
    @JvmField var soleCandidateRatio = 0.3f
    @JvmField var soleCandidateScore = 50000
    /** next-word results of the decoder reused for the same last word for this long (la, și: slow to look up) */
    /** a word only of the other language that the previous word predicts there is not respelled (green tea, not te-a) */
    @JvmField var ownLanguageTyped = true
    @JvmField var ownLanguageTypedMin = 2
    @JvmField var ownLanguagePrevious = true
    /** common chat abbreviations (pls, tbh, ms, pt) are kept as typed */
    @JvmField var keepTextingWords = true
    /** TastaPrevFix: dictionary pairs of a word typed without diacritics that copy its diacritic form's (as putea) */
    @JvmField var strippedPairs = true
    @JvmField var strippedPairsMin = 100
    @JvmField var strippedPairsRatio = 3
    /** TastaPrevFix: a lowercase typed word belongs to a language only as a lowercase word there (maine, not Maine) */
    @JvmField var exactTypedLanguages = true
    /** TastaPrevFix: a short Romanian word the next word decides (sa tasteze -> să, mă sunat -> m-a), from the subtitle
     *  pairs with the word before: on/off, how many times likelier the new form must be, and the fewest times the new
     *  form must have been seen before the next word */
    @JvmField var prevShortWords = true
    @JvmField var prevShortRatio = 5f
    @JvmField var prevShortMinPair = 20L
    /** TastaPrevFix: a one-slip correction (mowr -> mower) replaced by a better scored candidate the words around
     *  make far likelier (be more careful): on/off, the decoder score ratio over the correction, the ln margin */
    /** TastaPrevFix.realWord: a typed final vowel is never dropped (spalata -> spălată stays, not spălat) */
    @JvmField var realWordKeepsFinalVowel = true
    /** Suggest: a capital tapped twice before an apostrophe word (LLet's -> Let's, II'd -> I'd) */
    @JvmField var doubledCapitalApostrophe = true
    /** Suggest: an unknown capitalized word near Monday / French / English... (TastaText.ENGLISH_CAPITALS) */
    @JvmField var capitalWords = true
    /** InputLogic: suggestion strip updates while typing run without blocking the keys (commits still wait) */
    @JvmField var asyncStrip = true
    /** InputLogic: background strip requests take the text at the cursor from the connection's cache */
    @JvmField var cachedTextAtCursor = true
    /** TastaPrevFix: don' + an English next word -> don't, when the English pairs are this many times stronger */
    @JvmField var contractionNext = true
    @JvmField var contractionMinPair = 20L
    @JvmField var contractionRatio = 10L
    @JvmField var prevNearMiss = true
    @JvmField var prevNearMissRatio = 1.5f
    @JvmField var prevNearMissMargin = 3.0
    /** TastaPrevFix: a hyphen respelling that never precedes a common next word is undone (Sami a, not Să-mi a) */
    @JvmField var unpairedRespelling = true
    @JvmField var unpairedExpected = 50
    /** a rare dictionary word missing from the subtitle tables, one slip from a common one, is corrected (vani -> bani) */
    @JvmField var rareValid = true
    @JvmField var rareValidFrequency = 100
    @JvmField var rareValidCount = 3000
    /** final a / ă of a common word decided by the next word's pair counts too (aceasta carte -> această carte) */
    @JvmField var finalAPairs = true
    @JvmField var finalAPairsCommon = 10000
    @JvmField var finalAPairsMin = 50
    @JvmField var finalAPairsCap = 300
    @JvmField var finalAPairsStrongLeft = 200f
    /** letters in the wrong order -> the most common word with the same letters (aswmoe -> awesome) */
    @JvmField var anagrams = true
    @JvmField var anagramMinCount = 500
    @JvmField var anagramMinCount6 = 300
    @JvmField var anagramMinCountLong = 100
    @JvmField var anagramRatio = 3f
    @JvmField var anagramOverNear = 5f
    @JvmField var predictionWordCache = true
    @JvmField var predictionWordCacheMs = 600_000L
    /** a capital typed by hand may get diacritics when the dictionary writes the word with a capital (Franța) */
    @JvmField var properNounRespelling = true
    /** a rare dictionary word (olace, f 75) one slip from a far more common one (place): fixed too */
    @JvmField var rareTyped = true
    @JvmField var rareTypedMax = 80
    @JvmField var rareTypedFrequency = 140
    @JvmField var rareTypedLead = 40
    /** a correction of an unknown word gives way to a word with two letters swapped that is this much more common
     *  (raelly -> really, not rally; Cerd -> Cred, not Cerc) */
    @JvmField var swapOverDecoder = true
    @JvmField var swapOverDecoderLead = 10
    /** also when the typed letters are only a capitalized name in the dictionary (ady -> day, not Ady) */
    @JvmField var swapOverNames = true
    /** lowercase letters the decoder only capitalized into a rare name go to a common word a slip away (aare -> are) */
    @JvmField var rareNames = true
    /** the same for 2-3 letters: the decoder's next lowercase word with at least this frequency (wa -> was) */
    @JvmField var rareNamesShort = true
    @JvmField var rareNamesShortFrequency = 120
    /** hyphenated unknown words: each unknown part fixed on its own (gpod-looking -> good-looking) */
    @JvmField var hyphenParts = true
    /** two-slip search in every enabled language (osrrry -> sorry in a Romanian sentence) */
    @JvmField var twoSlipsAllLanguages = true
    /** also for the capital that starts a sentence (Wy -> Why): off, it turned names into words (Yanni -> Ani) */
    @JvmField var twoSlipsSentenceStart = false
    /** a word left as typed swapped for one a slip away when the words around it are this much likelier with it
     *  (natural log of the odds; TastaPairs), checked once the next word is typed */
    @JvmField var realWord = true
    @JvmField var realWordMargin = 8f
    /** the same when the words on both sides are of the other language than the word now there */
    @JvmField var realWordCrossMargin = 2f
    /** also the last word of a sentence when . ! ? is typed, from the word before only */
    @JvmField var realWordAtEnd = true
    /** completions after a word ranked by how often they follow it (TastaPairs): score = base + slope * ln P */
    @JvmField var completionContext = true
    @JvmField var completionContextBase = 200f
    @JvmField var completionContextSlope = 8f
    /** words that follow the previous word and start with what was typed, added as candidates, per language */
    @JvmField var completionFromPairs = 8

    /** "name=value,name=value" (debug benchmark only) */
    fun set(spec: String) {
        for (kv in spec.split(',').filter { it.contains('=') }) {
            val (k, v) = kv.split('=', limit = 2)
            val f = TastaTune::class.java.getDeclaredField(k.trim())
            when (f.type) {
                Float::class.javaPrimitiveType -> f.setFloat(null, v.toFloat())
                Int::class.javaPrimitiveType -> f.setInt(null, v.toInt())
                Boolean::class.javaPrimitiveType -> f.setBoolean(null, v.toBoolean())
            }
        }
    }
}
