package app.ladder.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.dp
import app.ladder.Action
import app.ladder.Fill
import app.ladder.GuardStatus
import app.ladder.NextStep
import com.github.takahirom.roborazzi.ExperimentalRoborazziApi
import com.github.takahirom.roborazzi.captureScreenRoboImage
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** 2026-11-27 TradingView 面板上的同一組數字，讓截圖可以直接跟 TV 對看。 */
internal val sampleStep = NextStep(
  asOf = "2026-11-27", close = 92.40, refPrice = 84.45, weightNow = 0.69, equity = 171_000.0,
  addPrice = 76.00, addShares = 721, addAmount = 55_000.0, weightAfterAdd = 0.82,
  cutPrice = 101.35, cutShares = 519, cutAmount = 53_000.0, weightAfterCut = 0.56,
  guard = GuardStatus(active = false, sma200 = 88.12, sma200Rising = true, detail = "空頭停止加碼：沒有觸發"),
  due = null,
)

@OptIn(ExperimentalRoborazziApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-xhdpi")
class ComponentShotTest {
  @get:Rule val compose = createComposeRule()

  @Test fun componentsLight() = shoot("phone-components-light.png") { Parts(sampleStep) }

  @Test fun componentsDark() = shoot("phone-components-dark.png", dark = true) { Parts(sampleStep) }

  @Test fun due() = shoot("phone-components-due.png") {
    val due = Fill("2026-11-27", Action.ADD, 75.8, 55_000.0, 721.0, 0.69, 0.82, "", 0.0)
    Parts(sampleStep.copy(close = 75.80, due = due))
  }

  @Test fun guardActiveDark() = shoot("phone-components-guard-dark.png", dark = true) {
    Parts(sampleStep.copy(close = 79.10, guard = GuardStatus(true, 80.5, false, "觸發中：收盤在 200 日均線下、均線下彎 → 到加碼價也不買，減碼照常")), guard = true)
  }

  @Test fun guardActive() = shoot("phone-components-guard.png") {
    Parts(
      sampleStep.copy(
        close = 79.10,
        guard = GuardStatus(true, 80.5, false, "觸發中：收盤在 200 日均線下、均線下彎 → 到加碼價也不買，減碼照常"),
      ),
      guard = true,
    )
  }

  @Composable
  private fun Parts(step: NextStep, guard: Boolean = false) {
    Column(
      Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface).padding(16.dp),
      verticalArrangement = Arrangement.spacedBy(12.dp),
      horizontalAlignment = Alignment.CenterHorizontally,
    ) {
      DueBanner(step, onRecord = {})
      PositionRing(step.weightNow, guard = guard, dueColor = dueRingColor(step.due))
      LevelCard(LevelKind.ADD, step, blocked = guard)
      LevelCard(LevelKind.CUT, step)
      GuardCard(step.guard)
      StatRow("未實現損益", "+4,288（+6.9%）", valueColor = pnlColor(4288.0))
    }
  }

  private fun shoot(name: String, dark: Boolean = false, content: @Composable () -> Unit) {
    compose.setContent { LadderAppTheme(darkTheme = dark, dynamicColor = false) { content() } }
    compose.waitForIdle()
    captureScreenRoboImage(File(System.getProperty("ladder.shots"), name).path)
  }
}
