package com.example.ui.theme

import android.os.Build
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext

private val CadenceDarkColorScheme = darkColorScheme(
    primary = SlateBluePrimary,
    onPrimary = OnDarkPrimary,
    secondary = SlateBlueSecondary,
    tertiary = SoftSteelTertiary,
    background = ObsidianBackground,
    onBackground = OnDarkSurface,
    surface = ObsidianSurface,
    onSurface = OnDarkSurface,
    surfaceVariant = ObsidianSurfaceHigh,
    onSurfaceVariant = OnDarkSurfaceVariant,
    outline = OutlineSubtle,
)

@Composable
fun CadenceTheme(
    dynamicColor: Boolean = true,
    content: @Composable () -> Unit,
) {
    val colorScheme =
        if (dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            dynamicDarkColorScheme(LocalContext.current)
        } else {
            CadenceDarkColorScheme
        }

    MaterialTheme(
        colorScheme = colorScheme,
        typography = Typography,
        content = content,
    )
}
