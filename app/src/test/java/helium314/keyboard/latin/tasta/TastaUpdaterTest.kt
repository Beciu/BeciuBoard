// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.latin.tasta

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TastaUpdaterTest {
    @Test fun newerVersions() {
        assertTrue(TastaUpdater.isNewer("1.0.4", "1.0.3"))
        assertTrue(TastaUpdater.isNewer("1.0.10", "1.0.9"))
        assertTrue(TastaUpdater.isNewer("1.1", "1.0.9"))
        assertTrue(TastaUpdater.isNewer("2.0.0", "1.9.9"))
    }

    @Test fun notNewer() {
        assertFalse(TastaUpdater.isNewer("1.0.3", "1.0.3"))
        assertFalse(TastaUpdater.isNewer("1.0.2", "1.0.3"))
        assertFalse(TastaUpdater.isNewer("1.0.3-beta", "1.0.3"))
        assertFalse(TastaUpdater.isNewer("1.0", "1.0.0"))
    }
}
