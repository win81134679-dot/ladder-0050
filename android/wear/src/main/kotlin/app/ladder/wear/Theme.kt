package app.ladder.wear

import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.wear.compose.material3.ColorScheme
import androidx.wear.compose.material3.MaterialTheme
import app.ladder.watchlink.Tone

/**
 * 手機深色主題的同一組顏色（主色 #2F5FC9 推出來的那套、加碼紅、減碼綠、保護淡紫），手錶一律深色底。
 * Tile 與 Compose 共用這些 ARGB，兩邊不會一深一淺。
 */
object WatchColors {
  const val PRIMARY = 0xFFB2C5FF.toInt()
  const val ADD = 0xFFFFB4A9.toInt()
  const val ON_ADD = 0xFF680003.toInt()
  const val CUT = 0xFF7DDC9A.toInt()
  const val ON_CUT = 0xFF00391B.toInt()
  const val GUARD = 0xFFD3BBFF.toInt()
  const val ON_GUARD = 0xFF3A1F6E.toInt()
  const val GUARD_CONTAINER = 0xFF4F3685.toInt()
  const val WARN = 0xFFFFE2A8.toInt()

  val scheme = ColorScheme(
    primary = Color(PRIMARY),
    onPrimary = Color(0xFF002B73),
    primaryContainer = Color(0xFF1D47A8),
    onPrimaryContainer = Color(0xFFDAE2FF),
    secondaryContainer = Color(0xFF404659),
    onSecondaryContainer = Color(0xFFDCE2F9),
    surfaceContainerLow = Color(0xFF1A1B21),
    surfaceContainer = Color(0xFF1E1F25),
    surfaceContainerHigh = Color(0xFF282A2F),
    onSurface = Color(0xFFE2E2E9),
    onSurfaceVariant = Color(0xFFC5C6D0),
    outline = Color(0xFF8F9099),
    outlineVariant = Color(0xFF44464F),
    background = Color.Black,
    onBackground = Color(0xFFE2E2E9),
  )

  fun tone(t: Tone): Color = Color(
    when (t) {
      Tone.ADD -> ADD
      Tone.CUT -> CUT
      Tone.GUARD -> GUARD
    },
  )

  fun onTone(t: Tone): Color = Color(
    when (t) {
      Tone.ADD -> ON_ADD
      Tone.CUT -> ON_CUT
      Tone.GUARD -> ON_GUARD
    },
  )
}

/** 數字一律等寬，跟手機一樣。 */
val Tnum = TextStyle(fontFeatureSettings = "tnum")

@Composable
fun LadderWatchTheme(content: @Composable () -> Unit) {
  MaterialTheme(colorScheme = WatchColors.scheme, content = content)
}
