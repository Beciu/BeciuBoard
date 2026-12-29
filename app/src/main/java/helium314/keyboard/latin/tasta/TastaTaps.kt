// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.latin.tasta

import helium314.keyboard.keyboard.Keyboard
import helium314.keyboard.latin.WordComposer
import java.lang.ref.WeakReference

/**
 * Tasta: where the keys of a typed word were hit. A finger that hits i at its edge towards o may have meant o; one that
 * hits i in the middle meant i. This tells "a ling day" (long) from "the ling" better than any word count.
 * out/loop-scripts/tap1.py: 70 -> 77 % of the slips onto a neighbouring key that make another word, as few correct words changed.
 */
class TastaTaps private constructor(private val x: IntArray, private val y: IntArray, private val keys: Keys) {

    /** the letter keys of a keyboard: the middle of each and its size */
    private class Keys(keyboard: Keyboard) {
        val keyboard = WeakReference(keyboard)
        val middleX = FloatArray(26)
        val middleY = FloatArray(26)
        val width = FloatArray(26)
        val height = FloatArray(26)
        init {
            for (key in keyboard.sortedKeys) {
                if (key.code <= 0 || key.code > 'z'.code) continue
                val i = key.code.toChar().lowercaseChar() - 'a'
                if (i !in 0..25) continue
                width[i] = key.width.toFloat()
                height[i] = key.height.toFloat()
                middleX[i] = key.x + width[i] / 2
                middleY[i] = key.y + height[i] / 2
            }
        }
        /** for the offsets of this user's fingers; g is in the middle of the letters */
        val area = if (width[6] <= 0f || height[6] <= 0f) null else TastaTouch.Area(middleX[6] + width[6] / 2, width[6], height[6])
    }

    /** how far tap [i] is from the middle of [letter], in keys, squared; negative if that isn't known */
    private fun distance(i: Int, letter: Char): Float {
        val k = letter - 'a'
        if (k !in 0..25 || keys.width[k] <= 0f || keys.height[k] <= 0f) return -1f
        val area = keys.area
        val dx = (x[i] - keys.middleX[k]) / keys.width[k] - if (area == null) 0f else TastaTouch.offsetX(area, x[i])
        val dy = (y[i] - keys.middleY[k]) / keys.height[k] - if (area == null) 0f else TastaTouch.offsetY(area, x[i])
        return dx * dx + dy * dy
    }

    /**
     * How much the taps speak for [word] and against [typed], on the scale of [TastaChannel.realWordScore]: 0 if the two
     * differ by anything but one letter next to the one that was hit, or if it isn't known where it was hit.
     */
    fun evidence(typed: String, word: String): Float = evidence(typed, word, WEIGHT, OFFSET, MOST)

    /** the same for a word of the other language than the words around it (TastaPrevFix.strayWord): out/loop-scripts/sw7.py */
    fun strayEvidence(typed: String, word: String): Float = evidence(typed, word, 1f, 5f, 6f)

    private fun evidence(typed: String, word: String, weight: Float, offset: Float, most: Float): Float {
        val t = TastaChannel.key(typed)
        val w = TastaChannel.key(word)
        // a letter with diacritics was held down: no slip
        if (t.length < 2 || t.length != w.length || t.length != x.size || !t.equals(typed, ignoreCase = true)) return 0f
        val i = t.indices.singleOrNull { t[it] != w[it] } ?: return 0f
        return (weight * (closer(i, t[i], w[i]) ?: return 0f) + offset).coerceIn(LEAST, most)
    }

    /** the same for a word of one letter; null if it isn't known where it was hit */
    fun letterEvidence(typed: Char, letter: Char): Float? =
        if (x.size != 1) null else closer(0, typed, letter)?.let { (it + OFFSET).coerceIn(LEAST, MOST) }

    /** how much better tap [i] fits the key [other] than the key [typed] next to it, in nats */
    private fun closer(i: Int, typed: Char, other: Char): Float? {
        if (x[i] < 0 || y[i] < 0 || !TastaChannel.near(typed, other)) return null
        val hit = distance(i, typed)
        val beside = distance(i, other)
        // nowhere near the key it is said to be on: another layout, a word that was opened again
        if (hit < 0f || beside < 0f || hit > 1f) return null
        return (hit - beside) / (2 * SPREAD * SPREAD)
    }

    /** [word] is what stays in the text for [typed]: where the fingers landed beside the keys that were meant */
    fun learn(typed: String, word: String) {
        val area = keys.area ?: return
        TastaTouch.use(area)
        val t = TastaChannel.key(typed)
        val w = TastaChannel.key(word)
        if (t.length != w.length || t.length != x.size || !t.equals(typed, ignoreCase = true)) return
        if (t.indices.any { t[it] != w[it] && !TastaChannel.near(t[it], w[it]) } || t.indices.count { t[it] != w[it] } > 1) return
        for (i in t.indices) {
            val k = w[i] - 'a'
            if (k !in 0..25 || x[i] < 0 || y[i] < 0 || keys.width[k] <= 0f || keys.height[k] <= 0f) continue
            val dx = (x[i] - keys.middleX[k]) / keys.width[k]
            val dy = (y[i] - keys.middleY[k]) / keys.height[k]
            if (dx * dx + dy * dy < 1.5f) TastaTouch.learn(area, x[i], dx, dy)
        }
        TastaTouch.learned()
    }

    companion object {
        /** how far a finger lands from where it aims, in keys (standard deviation) */
        private const val SPREAD = 0.25f
        private const val WEIGHT = 0.6f
        private const val OFFSET = 4f
        private const val LEAST = -8f
        private const val MOST = 4f

        private var lastKeys: Keys? = null

        /** the taps of the word being typed; null if it was swiped, opened again or not typed on [keyboard] */
        @JvmStatic
        fun of(composer: WordComposer, keyboard: Keyboard?): TastaTaps? {
            if (!TastaTune.tapEvidence || keyboard == null || !composer.isComposingWord || composer.isBatchMode || composer.isResumed) return null
            val size = composer.size()
            val pointers = composer.inputPointers
            if (size < 1 || pointers.pointerSize < size) return null
            val keys = lastKeys?.takeIf { it.keyboard.get() === keyboard } ?: Keys(keyboard).also { lastKeys = it }
            return TastaTaps(pointers.xCoordinates.copyOf(size), pointers.yCoordinates.copyOf(size), keys)
        }
    }
}
