package com.dergoogler.mmrl.ui.theme

import android.content.Context
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import com.dergoogler.mmrl.ui.theme.color.MMRLBaseDarkScheme
import com.dergoogler.mmrl.ui.theme.color.MMRLBaseLightScheme

sealed class Colors(
    val id: Int,
    val lightColorScheme: ColorScheme,
    val darkColorScheme: ColorScheme,
) {
    @RequiresApi(Build.VERSION_CODES.S)
    class Dynamic(
        context: Context,
    ) : Colors(
            id = id,
            lightColorScheme = dynamicLightColorScheme(context),
            darkColorScheme = dynamicDarkColorScheme(context),
        ) {
        companion object {
            @Suppress("ConstPropertyName")
            const val id = MonetThemePolicy.DYNAMIC_ID
        }
    }

    data object MMRLBase : Colors(
        id = MonetThemePolicy.FALLBACK_ID,
        lightColorScheme = MMRLBaseLightScheme,
        darkColorScheme = MMRLBaseDarkScheme,
    )

    companion object {
        /** Legacy persisted IDs are accepted without ever selecting a custom palette. */
        @JvmStatic
        fun Context.getThemeColor(id: Int): Colors =
            if (MonetThemePolicy.resolve(Build.VERSION.SDK_INT, id) == Dynamic.id &&
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                Dynamic(this)
            } else {
                MMRLBase
            }

        fun Context.getColorScheme(
            id: Int,
            darkMode: Boolean,
        ): ColorScheme {
            val color = getThemeColor(id)
            return when {
                darkMode -> color.darkColorScheme
                else -> color.lightColorScheme
            }
        }

        @Composable
        fun getColor(id: Int): Colors {
            val context = LocalContext.current
            return context.getThemeColor(id)
        }

        @Composable
        fun getColor(
            id: Int,
            darkMode: Boolean = isSystemInDarkTheme(),
        ): ColorScheme {
            val color = getColor(id)
            return when {
                darkMode -> color.darkColorScheme
                else -> color.lightColorScheme
            }
        }
    }
}

fun Color.darken(by: Float = 0.3f): Color =
    copy(
        red = red * by,
        green = green * by,
        blue = blue * by,
        alpha = alpha,
    )
