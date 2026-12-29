// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.latin.tasta

import android.content.Context
import android.content.SharedPreferences
import helium314.keyboard.keyboard.Key
import helium314.keyboard.keyboard.Keyboard

/**
 * Tasta: where this user's fingers land, compared with the middle of the keys. Most people hit a little low, and each thumb
 * a little to its own side, always the same way. Learned from the words that stay in the text (an average, kept on the
 * device, no words and no positions), and taken off before a tap is judged: by the dictionary search and by [TastaTaps].
 * A tap that falls on another letter only because of that offset types the letter that was meant ([aimedKey]).
 */
object TastaTouch {
    private const val TAG = "TastaTouch"
    private const val FILE = "tasta_touch"
    private const val KEY = "offsets"
    /** taps that count as none at the start, so that a few odd ones don't matter */
    private const val PRIOR = 60f
    /** taps remembered: a new way to hold the phone is learned within some messages */
    private const val MEMORY = 300f
    /** in keys: more than this is not a habit */
    private const val MOST = 0.35f
    /** in keys: less than this counts as none */
    private const val LEAST = 0.04f
    private const val SAVE_EVERY = 60

    /** the letter area of the keyboard the offsets are used on */
    class Area(@JvmField val middle: Float, @JvmField val width: Float, @JvmField val height: Float) {
        /** upright and sideways are held differently */
        val group get() = if (width > height * 1.2f) 4 else 0
    }

    @Volatile private var area: Area? = null
    /** for each of left x, y, right x, y (upright, then sideways): the sum of the offsets in keys, and how many */
    private val sums = FloatArray(8)
    private val counts = FloatArray(8)
    @Volatile private var offsets = FloatArray(8)
    private var prefs: SharedPreferences? = null
    private var unsaved = 0

    // Swipes: one finger does the whole word, so there is one offset for the whole keyboard, learned from swipes alone
    private const val KEY_SWIPES = "swipes"
    private const val SWIPE_PRIOR = 6f
    private const val SWIPE_MEMORY = 40f
    private const val SWIPE_SAVE_EVERY = 10
    /** a swipe says less than the taps of a word, and fewer are remembered: chance reaches further */
    private const val SWIPE_LEAST = 0.07f
    /** x, y (upright, then sideways): the sum of the offsets in keys; and how many */
    private val swipeSums = FloatArray(4)
    private val swipeCounts = FloatArray(2)
    @Volatile private var swipes = FloatArray(4)
    private var unsavedSwipes = 0

    @JvmStatic
    @Synchronized
    fun init(context: Context) {
        if (prefs != null) return
        val p = context.createDeviceProtectedStorageContext().getSharedPreferences(FILE, Context.MODE_PRIVATE)
        prefs = p
        runCatching {
            val saved = p.getString(KEY_SWIPES, null)?.split(' ')?.map { it.toFloat() } ?: return@runCatching
            if (saved.size != 6 || saved.any { !it.isFinite() }) return@runCatching
            for (i in 0 until 4) swipeSums[i] = saved[i]
            for (i in 0 until 2) swipeCounts[i] = saved[i + 4]
            refresh()
        }.onFailure { android.util.Log.e(TAG, "could not read the offsets of swipes", it) }
        runCatching {
            val saved = p.getString(KEY, null)?.split(' ')?.map { it.toFloat() } ?: return@runCatching
            if (saved.size != 16 || saved.any { !it.isFinite() }) return@runCatching
            for (i in 0 until 8) { sums[i] = saved[i]; counts[i] = saved[i + 8] }
            refresh()
        }.onFailure { android.util.Log.e(TAG, "could not read the offsets", it) }
        if (helium314.keyboard.latin.BuildConfig.DEBUG) android.util.Log.i(TAG, "read ${offsets.joinToString(" ") { "%.2f".format(it) }}")
    }

    fun use(area: Area) { this.area = area }

    @Synchronized
    fun reset() {
        sums.fill(0f)
        counts.fill(0f)
        swipeSums.fill(0f)
        swipeCounts.fill(0f)
        refresh()
    }

    private fun refresh() {
        val new = FloatArray(8) { (sums[it] / (counts[it] + PRIOR)).coerceIn(-MOST, MOST) }
        // a finger that aims well: chance alone gives small numbers, and they only disturb the dictionary search
        for (i in 0 until 8 step 2) if (new[i] * new[i] + new[i + 1] * new[i + 1] < LEAST * LEAST) { new[i] = 0f; new[i + 1] = 0f }
        offsets = new
        val s = FloatArray(4) { (swipeSums[it] / (swipeCounts[it / 2] + SWIPE_PRIOR)).coerceIn(-MOST, MOST) }
        for (i in 0 until 4 step 2) if (s[i] * s[i] + s[i + 1] * s[i + 1] < SWIPE_LEAST * SWIPE_LEAST) { s[i] = 0f; s[i + 1] = 0f }
        swipes = s
    }

    /** how far right of and below the keys the swipes of this user run, in keys */
    fun swipeX(sideways: Boolean) = if (!TastaTune.swipeOffsets) 0f else swipes[if (sideways) 2 else 0]
    fun swipeY(sideways: Boolean) = if (!TastaTune.swipeOffsets) 0f else swipes[if (sideways) 3 else 1]

    /** a swipe ran [dx], [dy] keys beside the keys of the word that was meant */
    @Synchronized
    fun learnSwipe(sideways: Boolean, dx: Float, dy: Float) {
        if (!TastaTune.swipeOffsets) return
        val g = if (sideways) 1 else 0
        if (swipeCounts[g] >= SWIPE_MEMORY) {
            swipeSums[2 * g] *= 1 - 1 / SWIPE_MEMORY
            swipeSums[2 * g + 1] *= 1 - 1 / SWIPE_MEMORY
            swipeCounts[g] = SWIPE_MEMORY - 1
        }
        swipeSums[2 * g] += dx
        swipeSums[2 * g + 1] += dy
        swipeCounts[g]++
        refresh()
        if (++unsavedSwipes < SWIPE_SAVE_EVERY) return
        unsavedSwipes = 0
        prefs?.edit()?.putString(KEY_SWIPES, (swipeSums.toList() + swipeCounts.toList()).joinToString(" "))?.apply()
        if (helium314.keyboard.latin.BuildConfig.DEBUG) android.util.Log.i(TAG, "swipes ${swipes.joinToString(" ") { "%.2f".format(it) }}")
    }

    /** a tap landed [dx], [dy] keys from the middle of the key that was meant */
    @Synchronized
    fun learn(area: Area, x: Int, dx: Float, dy: Float) {
        val i = area.group + if (x < area.middle) 0 else 2
        for ((k, d) in arrayOf(i to dx, i + 1 to dy)) {
            if (counts[k] >= MEMORY) { sums[k] *= 1 - 1 / MEMORY; counts[k] = MEMORY - 1 }
            sums[k] += d
            counts[k]++
        }
        unsaved++
    }

    /** after a word: the new offsets count from the next one on */
    @Synchronized
    fun learned() {
        refresh()
        if (unsaved < SAVE_EVERY) return
        unsaved = 0
        prefs?.edit()?.putString(KEY, (sums.toList() + counts.toList()).joinToString(" "))?.apply()
        if (helium314.keyboard.latin.BuildConfig.DEBUG) android.util.Log.i(TAG, "offsets ${offsets.joinToString(" ") { "%.2f".format(it) }}")
    }

    /** how far right of where it aimed the finger lands at [x], in keys */
    fun offsetX(area: Area, x: Int): Float = if (!TastaTune.touchOffsets) 0f else offsets[area.group + if (x < area.middle) 0 else 2]
    fun offsetY(area: Area, x: Int): Float = if (!TastaTune.touchOffsets) 0f else offsets[area.group + if (x < area.middle) 1 else 3]

    private class Keys(keyboard: Keyboard) {
        val keyboard = java.lang.ref.WeakReference(keyboard)
        val letters = keyboard.sortedKeys.filter { isLetter(it) }
        val area = letters.firstOrNull { it.code == 'g'.code || it.code == 'G'.code }
            ?.let { Area(it.x + it.width.toFloat(), it.width.toFloat(), it.height.toFloat()) }
    }
    private var keys: Keys? = null

    private fun isLetter(key: Key) = key.code in 'a'.code..'z'.code || key.code in 'A'.code..'Z'.code

    /** the letter key that was aimed at when the finger landed on [hit] at [x], [y]; other keys are what they are. UI thread only. */
    @JvmStatic
    fun aimedKey(keyboard: Keyboard, hit: Key?, x: Int, y: Int): Key? {
        if (hit == null || !TastaTune.touchKeys || !TastaTune.touchOffsets || !isLetter(hit)) return hit
        val k = keys?.takeIf { it.keyboard.get() === keyboard } ?: Keys(keyboard).also { keys = it }
        val a = k.area ?: return hit
        val dx = offsetX(a, x).coerceIn(-MOST_KEY, MOST_KEY)
        val dy = offsetY(a, x).coerceIn(-MOST_KEY, MOST_KEY)
        if (dx == 0f && dy == 0f) return hit
        val ax = Math.round(x - dx * a.width)
        val ay = Math.round(y - dy * a.height)
        var best = hit
        var least = hit.squaredDistanceToEdge(ax, ay)
        for (key in k.letters) {
            val d = key.squaredDistanceToEdge(ax, ay)
            if (d < least) { best = key; least = d }
        }
        return best
    }
    /** a tap is moved to another key by this much at most, in keys */
    private const val MOST_KEY = 0.25f

    /** the first [size] taps where they were aimed, for the dictionary search; [xs] or [ys] themselves if nothing is known */
    @JvmStatic
    fun aimed(xs: IntArray, ys: IntArray, size: Int, vertical: Boolean): IntArray {
        val from = if (vertical) ys else xs
        val a = area ?: return from
        if (!TastaTune.touchOffsets || size > from.size) return from
        val to = from.copyOf()
        for (i in 0 until size) {
            if (xs[i] < 0 || ys[i] < 0) continue
            to[i] = maxOf(0, Math.round(if (vertical) ys[i] - offsetY(a, xs[i]) * a.height else xs[i] - offsetX(a, xs[i]) * a.width))
        }
        return to
    }
}
