package com.shuto.happyvalley.niolocalbackend.ui

import android.app.Activity
import android.os.Build
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat

@Immutable
data class BackendSemanticColors(
    val isDark: Boolean,
    val canvas: Color,
    val surface: Color,
    val surfaceSecondary: Color,
    val hairline: Color,
    val textPrimary: Color,
    val textSecondary: Color,
    val blue: Color,
    val green: Color,
    val amber: Color,
    val red: Color,
    val violet: Color,
    val navContainer: Color,
    val navIndicator: Color
)

val LocalBackendColors = staticCompositionLocalOf {
    BackendSemanticColors(
        isDark = false,
        canvas = Color(0xFFF4F6FA),
        surface = Color.White,
        surfaceSecondary = Color(0xFFEDF1F7),
        hairline = Color.Black.copy(alpha = 0.06f),
        textPrimary = Color(0xFF181C23),
        textSecondary = Color(0xFF5D6778),
        blue = Color(0xFF285EA8),
        green = Color(0xFF1E7E54),
        amber = Color(0xFFB3631E),
        red = Color(0xFFBA342F),
        violet = Color(0xFF6B59A8),
        navContainer = Color.White,
        navIndicator = Color(0xFF285EA8).copy(alpha = 0.14f)
    )
}

private val LightFallbackColors = lightColorScheme(
    primary = Color(0xFF285EA8),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFD6E3FF),
    onPrimaryContainer = Color(0xFF001B3D),
    secondary = Color(0xFF1E7E54),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFADEED4),
    onSecondaryContainer = Color(0xFF002116),
    tertiary = Color(0xFF6B59A8),
    error = Color(0xFFBA342F),
    background = Color(0xFFF4F6FA),
    onBackground = Color(0xFF181C23),
    surface = Color(0xFFFFFFFF),
    onSurface = Color(0xFF181C23),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFF7F9FC),
    surfaceContainer = Color(0xFFEDF1F7),
    surfaceContainerHigh = Color(0xFFE3E9F2),
    outline = Color(0xFFD5DCE6),
    outlineVariant = Color(0xFFE2E7F0)
)

private val DarkFallbackColors = darkColorScheme(
    primary = Color(0xFF8FBDF2),
    onPrimary = Color(0xFF072B57),
    primaryContainer = Color(0xFF1A4378),
    onPrimaryContainer = Color(0xFFD6E3FF),
    secondary = Color(0xFF73D19E),
    onSecondary = Color(0xFF003824),
    secondaryContainer = Color(0xFF0E5239),
    onSecondaryContainer = Color(0xFFADEED4),
    tertiary = Color(0xFFBDA6F0),
    error = Color(0xFFF57D75),
    background = Color(0xFF0F1217),
    onBackground = Color(0xFFF0F3F7),
    surface = Color(0xFF191D24),
    onSurface = Color(0xFFF0F3F7),
    surfaceContainerLowest = Color(0xFF0B0E12),
    surfaceContainerLow = Color(0xFF191D24),
    surfaceContainer = Color(0xFF212731),
    surfaceContainerHigh = Color(0xFF2A313D),
    outline = Color(0xFF394252),
    outlineVariant = Color(0xFF2B323F)
)

@Composable
fun LocalBackendTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    dynamicColor: Boolean = true,
    content: @Composable () -> Unit
) {
    val context = LocalContext.current
    val colorScheme = when {
        dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
            if (darkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        }
        darkTheme -> DarkFallbackColors
        else -> LightFallbackColors
    }

    val semanticColors = if (darkTheme) {
        BackendSemanticColors(
            isDark = true,
            canvas = colorScheme.background,
            surface = colorScheme.surfaceContainerLow,
            surfaceSecondary = colorScheme.surfaceContainerHigh,
            hairline = Color.White.copy(alpha = 0.08f),
            textPrimary = colorScheme.onSurface,
            textSecondary = colorScheme.onSurfaceVariant,
            blue = colorScheme.primary,
            green = Color(0xFF73D19E),
            amber = Color(0xFFF2B563),
            red = colorScheme.error,
            violet = colorScheme.tertiary,
            navContainer = colorScheme.surfaceContainer,
            navIndicator = colorScheme.secondaryContainer
        )
    } else {
        BackendSemanticColors(
            isDark = false,
            canvas = colorScheme.background,
            surface = colorScheme.surfaceContainerLowest,
            surfaceSecondary = colorScheme.surfaceContainer,
            hairline = Color.Black.copy(alpha = 0.06f),
            textPrimary = colorScheme.onSurface,
            textSecondary = colorScheme.onSurfaceVariant,
            blue = colorScheme.primary,
            green = Color(0xFF1E7E54),
            amber = Color(0xFFB3631E),
            red = colorScheme.error,
            violet = colorScheme.tertiary,
            navContainer = colorScheme.surfaceContainer,
            navIndicator = colorScheme.secondaryContainer
        )
    }

    val shapes = Shapes(
        extraSmall = RoundedCornerShape(8.dp),
        small = RoundedCornerShape(12.dp),
        medium = RoundedCornerShape(18.dp),
        large = RoundedCornerShape(24.dp),
        extraLarge = RoundedCornerShape(28.dp)
    )

    val view = LocalView.current
    if (!view.isInEditMode) {
        SideEffect {
            val window = (view.context as? Activity)?.window
            if (window != null) {
                val controller = WindowCompat.getInsetsController(window, view)
                controller.isAppearanceLightStatusBars = !darkTheme
                controller.isAppearanceLightNavigationBars = !darkTheme
            }
        }
    }

    CompositionLocalProvider(LocalBackendColors provides semanticColors) {
        MaterialTheme(
            colorScheme = colorScheme,
            shapes = shapes,
            content = content
        )
    }
}

@Composable
fun BackendCard(
    modifier: Modifier = Modifier,
    backgroundColor: Color? = null,
    borderColor: Color? = null,
    contentPadding: PaddingValues = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
    content: @Composable ColumnScope.() -> Unit
) {
    val colors = LocalBackendColors.current
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        color = backgroundColor ?: colors.surface,
        border = BorderStroke(1.dp, borderColor ?: colors.hairline),
        tonalElevation = 1.dp
    ) {
        Column(modifier = Modifier.padding(contentPadding), content = content)
    }
}

@Composable
fun BackendSectionHeader(
    title: String,
    subtitle: String? = null,
    trailing: (@Composable () -> Unit)? = null
) {
    val colors = LocalBackendColors.current
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                color = colors.textPrimary
            )
            if (!subtitle.isNullOrBlank()) {
                Spacer(Modifier.height(2.dp))
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.textSecondary
                )
            }
        }
        if (trailing != null) {
            Spacer(Modifier.width(8.dp))
            trailing()
        }
    }
}

@Composable
fun BackendStatusPill(
    text: String,
    tint: Color,
    icon: ImageVector? = null,
    modifier: Modifier = Modifier
) {
    val colors = LocalBackendColors.current
    Surface(
        modifier = modifier.height(28.dp),
        shape = CircleShape,
        color = tint.copy(alpha = if (colors.isDark) 0.18f else 0.12f),
        border = BorderStroke(1.dp, tint.copy(alpha = 0.25f))
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            if (icon != null) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = tint,
                    modifier = Modifier.size(14.dp)
                )
            }
            Text(
                text = text,
                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                color = tint,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}
