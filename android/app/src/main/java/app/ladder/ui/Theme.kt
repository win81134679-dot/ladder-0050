package app.ladder.ui

import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.intl.LocaleList
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.unit.dp

/** VPN快傳 的色階（種子 #3B6FD8）。台股的漲跌色另放 [Market]，不用 primary／error 代替。 */
private val Light = lightColorScheme(
  primary = Color(0xFF2F5FC9),
  onPrimary = Color(0xFFFFFFFF),
  primaryContainer = Color(0xFFDAE2FF),
  onPrimaryContainer = Color(0xFF0E2C6B),
  inversePrimary = Color(0xFFB2C5FF),
  secondary = Color(0xFF575E71),
  onSecondary = Color(0xFFFFFFFF),
  secondaryContainer = Color(0xFFDCE2F9),
  onSecondaryContainer = Color(0xFF3F4759),
  tertiary = Color(0xFF006878),
  onTertiary = Color(0xFFFFFFFF),
  tertiaryContainer = Color(0xFFA9EDFF),
  onTertiaryContainer = Color(0xFF004E5B),
  error = Color(0xFFBA1A1A),
  onError = Color(0xFFFFFFFF),
  errorContainer = Color(0xFFFFDAD6),
  onErrorContainer = Color(0xFF93000A),
  background = Color(0xFFF8F9FF),
  onBackground = Color(0xFF1A1B21),
  surface = Color(0xFFF8F9FF),
  onSurface = Color(0xFF1A1B21),
  surfaceVariant = Color(0xFFE1E2EC),
  onSurfaceVariant = Color(0xFF44464F),
  surfaceTint = Color(0xFF2F5FC9),
  inverseSurface = Color(0xFF2F3036),
  inverseOnSurface = Color(0xFFF1F0F7),
  outline = Color(0xFF757780),
  outlineVariant = Color(0xFFC5C6D0),
  scrim = Color(0xFF000000),
  surfaceBright = Color(0xFFF8F9FF),
  surfaceDim = Color(0xFFD9D9E0),
  surfaceContainerLowest = Color(0xFFFFFFFF),
  surfaceContainerLow = Color(0xFFF2F3FA),
  surfaceContainer = Color(0xFFECEDF5),
  surfaceContainerHigh = Color(0xFFE6E8F0),
  surfaceContainerHighest = Color(0xFFE0E2EA),
)

private val Dark = darkColorScheme(
  primary = Color(0xFFB2C5FF),
  onPrimary = Color(0xFF002B73),
  primaryContainer = Color(0xFF1D47A8),
  onPrimaryContainer = Color(0xFFDAE2FF),
  inversePrimary = Color(0xFF2F5FC9),
  secondary = Color(0xFFC0C6DC),
  onSecondary = Color(0xFF2A3042),
  secondaryContainer = Color(0xFF404659),
  onSecondaryContainer = Color(0xFFDCE2F9),
  tertiary = Color(0xFF80D3E8),
  onTertiary = Color(0xFF00363F),
  tertiaryContainer = Color(0xFF004E5A),
  onTertiaryContainer = Color(0xFFA9EDFF),
  error = Color(0xFFFFB4AB),
  onError = Color(0xFF690005),
  errorContainer = Color(0xFF93000A),
  onErrorContainer = Color(0xFFFFDAD6),
  background = Color(0xFF111318),
  onBackground = Color(0xFFE2E2E9),
  surface = Color(0xFF111318),
  onSurface = Color(0xFFE2E2E9),
  surfaceVariant = Color(0xFF44464F),
  onSurfaceVariant = Color(0xFFC5C6D0),
  surfaceTint = Color(0xFFB2C5FF),
  inverseSurface = Color(0xFFE2E2E9),
  inverseOnSurface = Color(0xFF2F3036),
  outline = Color(0xFF8F9099),
  outlineVariant = Color(0xFF44464F),
  scrim = Color(0xFF000000),
  surfaceBright = Color(0xFF37393E),
  surfaceDim = Color(0xFF111318),
  surfaceContainerLowest = Color(0xFF0C0E13),
  surfaceContainerLow = Color(0xFF1A1B21),
  surfaceContainer = Color(0xFF1E1F25),
  surfaceContainerHigh = Color(0xFF282A2F),
  surfaceContainerHighest = Color(0xFF33353A),
)

private val LadderShapes = Shapes(
  extraSmall = RoundedCornerShape(8.dp),
  small = RoundedCornerShape(12.dp),
  medium = RoundedCornerShape(16.dp),
  large = RoundedCornerShape(24.dp),
  extraLarge = RoundedCornerShape(28.dp),
)

/**
 * 中文排版：zh-TW 讓標點與 CJK 符號走繁中字形（不指定會看起來像簡中或日文）；
 * Paragraph 斷行遵守禁則，不把「（」留在行尾，也不留只剩一字的最後一行。
 */
private val TwLineBreak = LineBreak(LineBreak.Strategy.HighQuality, LineBreak.Strictness.Strict, LineBreak.WordBreak.Default)

private fun TextStyle.tw(): TextStyle = copy(lineBreak = TwLineBreak, localeList = LocaleList("zh-TW"))

private val LadderTypography = Typography().let { t ->
  Typography(
    displayLarge = t.displayLarge.tw(), displayMedium = t.displayMedium.tw(), displaySmall = t.displaySmall.tw(),
    headlineLarge = t.headlineLarge.tw(), headlineMedium = t.headlineMedium.tw(), headlineSmall = t.headlineSmall.tw(),
    titleLarge = t.titleLarge.tw(), titleMedium = t.titleMedium.tw(), titleSmall = t.titleSmall.tw(),
    bodyLarge = t.bodyLarge.tw(), bodyMedium = t.bodyMedium.tw(), bodySmall = t.bodySmall.tw(),
    labelLarge = t.labelLarge.tw(), labelMedium = t.labelMedium.tw(), labelSmall = t.labelSmall.tw(),
  )
}

/** True when the system's "Remove animations" is on: motion then becomes a plain fade or an instant change. */
val LocalReduceMotion = staticCompositionLocalOf { false }

@Composable
fun LadderTheme(
  darkTheme: Boolean = isSystemInDarkTheme(),
  dynamicColor: Boolean = true,
  content: @Composable () -> Unit,
) {
  val context = LocalContext.current
  val scheme = when {
    dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ->
      if (darkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
    darkTheme -> Dark
    else -> Light
  }
  val reduceMotion = remember(context) {
    Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
  }
  CompositionLocalProvider(LocalReduceMotion provides reduceMotion) {
    MaterialTheme(colorScheme = scheme, shapes = LadderShapes, typography = LadderTypography, content = content)
  }
}

/** 台股配色：加碼／上漲＝紅、減碼／下跌＝綠；保護中＝淡紫；[line]＝持股 % 走勢的橘線（跟 TV 版圖例同色系）。深淺色各一組，對比都對 surface 驗過 4.5:1。 */
data class MarketColors(
  val add: Color, val onAdd: Color, val addContainer: Color,
  val cut: Color, val onCut: Color, val cutContainer: Color,
  val guard: Color, val guardContainer: Color,
  /** 提醒但不擋的警告（例如預備金變負）：琥珀色，不用 error 紅，因為紅在這個 App 代表加碼／買。 */
  val warnContainer: Color, val onWarnContainer: Color,
  val line: Color,
)

private val MarketLight = MarketColors(
  add = Color(0xFFC62828), onAdd = Color.White, addContainer = Color(0xFFFFDAD5),
  cut = Color(0xFF1B7A43), onCut = Color.White, cutContainer = Color(0xFFC8F0D2),
  guard = Color(0xFF6B4FA0), guardContainer = Color(0xFFEBDDFF),
  warnContainer = Color(0xFFFFE2A8), onWarnContainer = Color(0xFF4A3300),
  line = Color(0xFFB85A00),
)
private val MarketDark = MarketColors(
  add = Color(0xFFFFB4A9), onAdd = Color(0xFF680003), addContainer = Color(0xFF8C1D18),
  cut = Color(0xFF7DDC9A), onCut = Color(0xFF00391B), cutContainer = Color(0xFF00522B),
  guard = Color(0xFFD3BBFF), guardContainer = Color(0xFF4F3685),
  warnContainer = Color(0xFF5C4300), onWarnContainer = Color(0xFFFFE2A8),
  line = Color(0xFFFFB77C),
)

val LocalMarket = staticCompositionLocalOf { MarketLight }

object Market {
  val colors: MarketColors @Composable get() = LocalMarket.current
}

@Composable
fun LadderAppTheme(darkTheme: Boolean = isSystemInDarkTheme(), dynamicColor: Boolean = true, content: @Composable () -> Unit) {
  CompositionLocalProvider(LocalMarket provides if (darkTheme) MarketDark else MarketLight) {
    LadderTheme(darkTheme, dynamicColor, content)
  }
}
