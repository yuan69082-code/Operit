package com.ai.assistance.operit.ui.theme

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import com.ai.assistance.operit.R

/** Public-page appearance only. Conversation themes keep their own saved preferences. */
val LocalWarmIslandAppearance = staticCompositionLocalOf { false }

internal val WarmIslandColors = lightColorScheme(
    primary = Color(0xFF816653), onPrimary = Color(0xFFFFFBF5),
    primaryContainer = Color(0xFFEEDDCF), onPrimaryContainer = Color(0xFF493A30),
    secondary = Color(0xFF727B63), onSecondary = Color(0xFFFFFCF6),
    secondaryContainer = Color(0xFFE6E9DD), onSecondaryContainer = Color(0xFF444D3B),
    tertiary = Color(0xFF887689), onTertiary = Color.White,
    tertiaryContainer = Color(0xFFEDE2EB), onTertiaryContainer = Color(0xFF514353),
    background = Color(0xFFFFF9F0), onBackground = Color(0xFF51473E),
    surface = Color(0xFFFFFAF3), onSurface = Color(0xFF51473E),
    surfaceVariant = Color(0xFFF0E7DD), onSurfaceVariant = Color(0xFF75685D),
    surfaceContainerLowest = Color(0xFFFFFCF7), surfaceContainerLow = Color(0xFFFBF3E9),
    surfaceContainer = Color(0xFFF6EDE3), surfaceContainerHigh = Color(0xFFF0E6DA),
    surfaceContainerHighest = Color(0xFFE9DED1),
    outline = Color(0xFFA99A8B), outlineVariant = Color(0xFFDDD0C1),
)

@Composable
internal fun WarmIslandBackground(modifier: Modifier = Modifier) {
    Image(painterResource(R.drawable.warm_island_background), contentDescription = null,
        modifier = modifier.fillMaxSize(), contentScale = ContentScale.Crop)
}

/** Let the one shared backdrop show through; do not decode another image for every page. */
@Composable
internal fun rootPageColor(): Color =
    if (LocalWarmIslandAppearance.current || LocalThemePreferenceSnapshot.current.useBackgroundImage)
        Color.Transparent else MaterialTheme.colorScheme.background
