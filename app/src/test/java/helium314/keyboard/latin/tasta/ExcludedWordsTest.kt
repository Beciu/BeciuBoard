// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.latin.tasta

import android.content.Context
import androidx.core.content.edit
import androidx.test.core.app.ApplicationProvider
import helium314.keyboard.latin.utils.prefs
import org.junit.Before
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
class ExcludedWordsTest {
    private lateinit var ctx: Context

    @Before fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        ctx.prefs().edit { clear() }
        ExcludedWords.reload(ctx)
    }

    @Test fun undoKeepsTheTypedWordNotTheCorrection() {
        ExcludedWords.recordUndo(ctx, "țin", "tik")
        assertTrue(ExcludedWords.isKeptAsTyped("tik")) // for this session already
        assertFalse(ExcludedWords.recordUndo(ctx, "țin", "tik"))
        assertTrue(ExcludedWords.recordUndo(ctx, "țin", "tik")) // third undo: kept for good
        assertEquals("țin", ExcludedWords.kept()["tik"]?.correctedTo)
        assertFalse(ExcludedWords.isExcluded("țin")) // still suggested for other words
        assertFalse(ExcludedWords.isKeptAsTyped("tin"))
        // survives a restart
        ExcludedWords.reload(ctx)
        assertTrue(ExcludedWords.isKeptAsTyped("Tik"))
        ExcludedWords.unkeep(ctx, "tik")
        assertFalse(ExcludedWords.isKeptAsTyped("tik"))
    }

    @Test fun capitalizationOnlyIsNotCounted() {
        repeat(3) { ExcludedWords.recordUndo(ctx, "Tom", "tom") }
        assertFalse(ExcludedWords.isKeptAsTyped("tom"))
    }

    @Test fun oldExclusionsMoveToTheKeptList() {
        ctx.prefs().edit {
            putString(ExcludedWords.PREF_EXCLUDED, """{"țin":{"reason":"undone","count":3,"typed":"tik"},"foo":{"reason":"manual"}}""")
            putString("tasta_undo_counts", """{"bar":2}""")
        }
        ExcludedWords.reload(ctx)
        assertFalse(ExcludedWords.isExcluded("țin"))
        assertTrue(ExcludedWords.isExcluded("foo"))
        assertTrue(ExcludedWords.isKeptAsTyped("tik"))
        assertTrue(ExcludedWords.pending().isEmpty())
        assertFalse(ctx.prefs().contains("tasta_undo_counts"))
    }

    @Test fun `an undo taken back leaves no trace`() {
        ExcludedWords.recordUndo(ctx, "vină", "vina")
        assertTrue(ExcludedWords.isKeptAsTyped("vina"))
        ExcludedWords.withdrawUndo(ctx)
        assertFalse(ExcludedWords.isKeptAsTyped("vina"))
        assertFalse(ExcludedWords.pending().containsKey("vina"))
        repeat(3) { ExcludedWords.recordUndo(ctx, "vină", "vina") }
        ExcludedWords.withdrawUndo(ctx) // back to two, not on the list for good
        assertFalse(ExcludedWords.kept().containsKey("vina"))
        ExcludedWords.recordUndo(ctx, "Tom", "tom") // only a capital: no undo, and nothing older to take back
        ExcludedWords.withdrawUndo(ctx)
        assertTrue(ExcludedWords.pending()["vina"] == 2)
    }
}
