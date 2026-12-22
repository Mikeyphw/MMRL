package com.dergoogler.mmrl.ui.theme

import org.junit.Assert.assertEquals
import org.junit.Test

class MonetThemePolicyTest {
    @Test fun legacyAndInvalidPaletteIdsCannotOverrideMonetOrFallback() {
        for (id in listOf(-100, -1, 0, 1, 2, 3, 4, 5, 6, 7, 999, Int.MAX_VALUE)) {
            assertEquals(MonetThemePolicy.DYNAMIC_ID, MonetThemePolicy.resolve(31, id))
            assertEquals(MonetThemePolicy.DYNAMIC_ID, MonetThemePolicy.resolve(36, id))
            assertEquals(MonetThemePolicy.FALLBACK_ID, MonetThemePolicy.resolve(30, id))
            assertEquals(MonetThemePolicy.FALLBACK_ID, MonetThemePolicy.resolve(23, id))
        }
    }
}
