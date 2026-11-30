package app.ladder.wear

import android.app.Application
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.performScrollToIndex
import com.github.takahirom.roborazzi.ExperimentalRoborazziApi
import com.github.takahirom.roborazzi.RobolectricDeviceQualifiers
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.captureScreenRoboImage
import java.io.File
import java.time.Instant
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** 圓形大錶面的整頁截圖，裁成圓形（看得出有沒有被切掉），輸出到 .impeccable/review/watch-*.png。資料是 docs/vectors 的三份。 */
@OptIn(ExperimentalRoborazziApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = RobolectricDeviceQualifiers.WearOSLargeRound, application = Application::class)
class WatchShotTest {
  @get:Rule val compose = createComposeRule()

  private val cases: List<JsonObject> = run {
    val text = javaClass.getResourceAsStream("/watch_summary.json")!!.readBytes().toString(Charsets.UTF_8)
    Json.parseToJsonElement(text).jsonObject["cases"]!!.jsonArray.map { it.jsonObject }
  }

  private fun view(i: Int, now: String? = null): WatchView =
    viewOf(listOf(cases[i]["summary"].toString().toByteArray()), Instant.parse(now ?: cases[i]["now"]!!.jsonPrimitive.content))

  private val crop = RoborazziOptions(recordOptions = RoborazziOptions.RecordOptions(applyDeviceCrop = true))

  private fun shoot(v: WatchView, name: String, scrollTo: List<Int> = emptyList()) {
    compose.setContent { LadderWatchTheme { WatchApp(v, onOpenPhone = {}) } }
    capture("$name.png")
    scrollTo.forEachIndexed { n, index ->
      compose.onNode(hasScrollToIndexAction()).performScrollToIndex(index)
      capture("$name-${n + 2}.png")
    }
  }

  private fun capture(file: String) {
    compose.waitForIdle()
    captureScreenRoboImage(File(System.getProperty("ladder.shots"), file).path, crop)
  }

  @Test fun intraday() = shoot(view(0), "watch-intraday", scrollTo = listOf(2, 4, 5))

  @Test fun due() = shoot(view(1), "watch-due", scrollTo = listOf(2, 4, 6))

  @Test fun entryGuarded() = shoot(view(2), "watch-entry", scrollTo = listOf(2, 4, 6))

  @Test fun stale() = shoot(view(0, now = "2026-11-30T03:00:00Z"), "watch-stale", scrollTo = listOf(5))

  @Test fun empty() = shoot(WatchView.Empty, "watch-empty")
}
