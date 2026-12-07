package com.example.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp

private val MetaAutoDarkColorScheme = darkColorScheme(
  primary = NeonGreen,
  onPrimary = DeepSpaceBg,
  primaryContainer = NeonGreenDim,
  onPrimaryContainer = NeonGreen,
  secondary = NeonBlue,
  onSecondary = DeepSpaceBg,
  secondaryContainer = NeonBlueDim,
  onSecondaryContainer = NeonBlue,
  tertiary = CyberAmber,
  onTertiary = DeepSpaceBg,
  background = DeepDarkBg,
  onBackground = TextPrimary,
  surface = GlassSurface,
  onSurface = TextPrimary,
  surfaceVariant = GlassSurfaceElevated,
  onSurfaceVariant = TextSecondary,
  outline = BorderGlass,
  outlineVariant = BorderSubtle,
  error = CyberRed,
  onError = TextPrimary,
  errorContainer = CyberRedDim,
  onErrorContainer = CyberRed,
)

private val MetaAutoShapes = Shapes(
  small = RoundedCornerShape(10.dp),
  medium = RoundedCornerShape(14.dp),
  large = RoundedCornerShape(20.dp),
)

@Composable
fun MetaAutoProTheme(
  content: @Composable () -> Unit,
) {
  MaterialTheme(
    colorScheme = MetaAutoDarkColorScheme,
    typography = MetaAutoTypography,
    shapes = MetaAutoShapes,
    content = content,
  )
}
