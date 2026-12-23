// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.latin.tasta

import android.util.Log
import helium314.keyboard.latin.BuildConfig

/**
 * Tasta: timing of the paths that run on every key (debug builds only; release builds skip it all).
 * Each section keeps its last [WINDOW] times; every [WINDOW] samples it logs count, median, 95th percentile and
 * maximum in microseconds under the tag TastaPerf. Use: `val t = TastaPerf.start()` ... `TastaPerf.end("suggest", t)`.
 */
object TastaPerf {
    private const val WINDOW = 200
    private val enabled = BuildConfig.DEBUG
    private val samples = HashMap<String, LongArray>()
    private val counts = HashMap<String, Int>()

    @JvmStatic fun start(): Long = if (enabled) System.nanoTime() else 0L

    /** ends [section] started at [startNanos] and returns the start of the next one */
    @JvmStatic fun lap(section: String, startNanos: Long): Long {
        end(section, startNanos)
        return start()
    }

    /** logs a rare event at once (debug builds only) */
    @JvmStatic fun event(what: String) {
        if (enabled) Log.w("TastaPerf", "event $what")
    }

    @JvmStatic fun end(section: String, startNanos: Long) {
        if (!enabled) return
        val micros = (System.nanoTime() - startNanos) / 1000
        synchronized(this) {
            val a = samples.getOrPut(section) { LongArray(WINDOW) }
            val n = counts[section] ?: 0
            a[n % WINDOW] = micros
            counts[section] = n + 1
            if ((n + 1) % WINDOW == 0) {
                val s = a.sortedArray()
                Log.i("TastaPerf", "$section n=${n + 1} p50=${s[WINDOW / 2]}us p95=${s[WINDOW * 95 / 100]}us max=${s[WINDOW - 1]}us")
            }
        }
    }
}
