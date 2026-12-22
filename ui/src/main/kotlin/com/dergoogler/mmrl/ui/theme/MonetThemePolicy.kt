package com.dergoogler.mmrl.ui.theme

/** Preserve the serialized preference field, but do not allow old palette IDs to override Monet. */
object MonetThemePolicy {
    const val DYNAMIC_ID = -1
    const val FALLBACK_ID = 7

    @Suppress("UNUSED_PARAMETER")
    fun resolve(sdk: Int, savedPaletteId: Int): Int =
        if (sdk >= 31) DYNAMIC_ID else FALLBACK_ID
}
