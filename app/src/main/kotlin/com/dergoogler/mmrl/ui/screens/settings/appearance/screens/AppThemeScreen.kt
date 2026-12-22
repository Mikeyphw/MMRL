package com.dergoogler.mmrl.ui.screens.settings.appearance.screens

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.unit.dp
import android.os.Build
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import com.dergoogler.mmrl.R
import com.dergoogler.mmrl.ui.component.ScaffoldDefaults
import com.dergoogler.mmrl.ui.component.SettingsScaffold
import com.dergoogler.mmrl.ui.providable.LocalSettings
import com.dergoogler.mmrl.ui.providable.LocalUserPreferences
import com.dergoogler.mmrl.ui.screens.settings.appearance.items.DarkModeItem
import com.dergoogler.mmrl.ui.screens.settings.appearance.items.ExampleItem
import com.dergoogler.mmrl.ui.screens.settings.appearance.items.TitleItem
import com.ramcosta.composedestinations.annotation.Destination
import com.ramcosta.composedestinations.annotation.RootGraph

@Destination<RootGraph>
@Composable
fun AppThemeScreen() {
    val userPreferences = LocalUserPreferences.current
    val viewModel = LocalSettings.current

    SettingsScaffold(
        modifier = ScaffoldDefaults.settingsScaffoldScrollModifier,
        title = R.string.settings_app_theme,
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            ExampleItem()
        }

        TitleItem(text = stringResource(id = R.string.app_theme_palette))
        Text(
            text = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
                "Dynamic colors follow your system wallpaper." else "Default Material colors (Android versions before 12).",
            modifier = Modifier.padding(horizontal = 18.dp, vertical = 12.dp),
            style = MaterialTheme.typography.bodyMedium,
        )

        TitleItem(text = stringResource(id = R.string.app_theme_dark_theme))
        DarkModeItem(
            darkMode = userPreferences.darkMode,
            onChange = viewModel::setDarkTheme,
        )
    }
}
