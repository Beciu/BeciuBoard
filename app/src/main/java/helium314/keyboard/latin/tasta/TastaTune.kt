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
