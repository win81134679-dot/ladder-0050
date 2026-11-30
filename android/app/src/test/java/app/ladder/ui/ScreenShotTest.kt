package app.ladder.ui

import android.app.Application
import androidx.compose.runtime.Composable
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import app.ladder.CashMove
import app.ladder.Opening
import app.ladder.RefMode
import app.ladder.Rules
import app.ladder.Side
import app.ladder.Trade
import app.ladder.TradeKind
import app.ladder.quote.Quote
import app.ladder.quote.QuoteKind
import app.ladder.quote.QuoteSource
import app.ladder.testing.MutableClock
import com.github.takahirom.roborazzi.ExperimentalRoborazziApi
import com.github.takahirom.roborazzi.captureScreenRoboImage
import java.io.File
import java.time.Instant
import java.time.LocalDate
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** 整頁截圖：假的 Store 與行情，不連網。輸出到 .impeccable/review/ 給人看。 */
@OptIn(ExperimentalRoborazziApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-xhdpi", application = Application::class)
class ScreenShotTest {
  @get:Rule val compose = createComposeRule()

  private val opening = Opening("2026-11-01", 1277.0, 86.43, 53_000.0, 84.45)

  private fun realAccount(env: ShotEnv, o: Opening = opening) = env.store.setOpening(o)

  @Test fun homeLight() {
    // 盤中（13:12）：資料到前一天，多一行富果盤中價。
    val bars = ShotBars.bars.dropLast(1)
    val clock = MutableClock(Instant.parse("2026-11-27T05:12:00Z"))
    val env = ShotEnv(clock, bars, Quote(91.80, Instant.parse("2026-11-27T05:12:00Z"), QuoteSource.FUGLE, QuoteKind.TRADE, LocalDate.parse("2026-11-27")))
    env.store.updateSettings { it.copy(finlabToken = "x".repeat(64)) }
    realAccount(env)
    shoot("phone-home-light.png") { LadderRoot(env.model) }
  }

  @Test fun homeDark() {
    val env = ShotEnv()
    env.store.updateSettings { it.copy(finlabToken = "x".repeat(64)) }
    realAccount(env)
    shoot("phone-home-dark.png", dark = true) { LadderRoot(env.model) }
  }

  @Test fun homeDue() {
    val env = ShotEnv()
    env.store.updateSettings { it.copy(finlabToken = "x".repeat(64)) }
    env.store.setRules(Rules(refMode = RefMode.MY_FILL_PRICE))
    realAccount(env, opening.copy(refPrice = 103.0))
    shoot("phone-home-due.png") { LadderRoot(env.model) }
  }

  @Test fun homeEntry() {
    val env = ShotEnv()
    env.store.updateSettings { it.copy(finlabToken = "x".repeat(64)) }
    shoot("phone-home-entry.png") { LadderRoot(env.model) }
  }

  @Test fun homeEmpty() {
    val env = ShotEnv(bars = null)
    shoot("phone-home-empty.png") { LadderRoot(env.model) }
  }

  private fun accountEnv(): ShotEnv {
    val env = ShotEnv()
    env.store.updateSettings { it.copy(finlabToken = "x".repeat(64)) }
    realAccount(env)
    env.store.upsertTrade(Trade("t1", "2026-11-21", Side.BUY, 321.0, 84.30, 11.0, null, TradeKind.ADD, "2026-11-20", 84.45, "零股盤中"))
    env.store.upsertTrade(Trade("t2", "2026-11-26", Side.SELL, 50.0, 92.85, null, null, TradeKind.MANUAL))
    env.store.addCashMove(CashMove("2026-11-25", 10_000.0, "11 月入金"))
    return env
  }

  @Test fun account() {
    val env = accountEnv()
    shoot("phone-account.png") { LadderRoot(env.model, initial = Screen.ACCOUNT) }
  }

  @Test fun accountTradeSheet() {
    val env = accountEnv()
    compose.setContent { LadderAppTheme(darkTheme = false, dynamicColor = false) { AccountScreen(env.model, TradeDraft(TradeKind.ADD, Side.BUY, 721), onDraftConsumed = {}) } }
    compose.waitForIdle()
    compose.onNodeWithTag("trade-price").performTextInput("76.10")
    capture("phone-account-trade-sheet.png")
  }

  @Test fun depositSheet() {
    val env = accountEnv()
    compose.setContent { LadderAppTheme(darkTheme = false, dynamicColor = false) { AccountScreen(env.model, null, onDraftConsumed = {}, initialSheet = AccountSheet.Deposit) } }
    compose.waitForIdle()
    compose.onNodeWithTag("deposit-amount").performTextInput("20000")
    capture("phone-deposit-sheet.png")
  }

  @Test fun history() {
    val env = ShotEnv()
    env.store.updateSettings { it.copy(finlabToken = "x".repeat(64)) }
    shoot("phone-history.png") { LadderRoot(env.model, initial = Screen.HISTORY) }
  }

  @Test fun settingsTop() {
    val env = ShotEnv()
    env.store.updateSettings { it.copy(finlabToken = "x".repeat(64)) }
    shoot("phone-settings-top.png") { LadderRoot(env.model, initial = Screen.SETTINGS) }
  }

  private fun syncShot(env: ShotEnv, name: String) {
    compose.setContent { LadderAppTheme(darkTheme = false, dynamicColor = false) { LadderRoot(env.model, initial = Screen.SETTINGS) } }
    compose.waitForIdle()
    compose.onNodeWithTag("settings-list").performScrollToNode(hasText("會自動同步同一份資料", substring = true))
    capture(name)
  }

  @Test @Config(sdk = [35], qualifiers = "w411dp-h1700dp-xhdpi", application = Application::class) fun settingsSyncSignedOut() {
    val env = ShotEnv()
    env.store.updateSettings { it.copy(finlabToken = "x".repeat(64)) }
    syncShot(env, "phone-settings-sync-signed-out.png")
  }

  @Test @Config(sdk = [35], qualifiers = "w411dp-h1700dp-xhdpi", application = Application::class) fun settingsSyncSignedIn() {
    val env = ShotEnv()
    env.store.updateSettings { it.copy(finlabToken = "x".repeat(64), firebaseSync = true) }
    env.store.setSession("me@gmail.com", "uid-1", "refresh-token")
    syncShot(env, "phone-settings-sync-signed-in.png")
  }

  @Test @Config(sdk = [35], qualifiers = "w411dp-h1700dp-xhdpi", application = Application::class) fun settingsSyncNoGoogle() {
    val env = ShotEnv(googleClientId = "")
    env.store.updateSettings { it.copy(finlabToken = "x".repeat(64)) }
    syncShot(env, "phone-settings-sync-no-google.png")
  }

  // 整頁（手機高度放大到 1700dp）：看得到畫面下半部的卡片與清單，折行才查得完。
  @Test @Config(sdk = [35], qualifiers = "w411dp-h1700dp-xhdpi", application = Application::class) fun homeLightTall() {
    val bars = ShotBars.bars.dropLast(1)
    val clock = MutableClock(Instant.parse("2026-11-27T05:12:00Z"))
    val env = ShotEnv(clock, bars, Quote(91.80, Instant.parse("2026-11-27T05:12:00Z"), QuoteSource.FUGLE, QuoteKind.TRADE, LocalDate.parse("2026-11-27")))
    env.store.updateSettings { it.copy(finlabToken = "x".repeat(64)) }
    realAccount(env)
    shoot("phone-home-light-tall.png") { LadderRoot(env.model) }
  }

  @Test @Config(sdk = [35], qualifiers = "w411dp-h1700dp-xhdpi", application = Application::class) fun homeEntryTall() {
    val env = ShotEnv()
    env.store.updateSettings { it.copy(finlabToken = "x".repeat(64)) }
    shoot("phone-home-entry-tall.png") { LadderRoot(env.model) }
  }

  @Test @Config(sdk = [35], qualifiers = "w411dp-h1700dp-xhdpi", application = Application::class) fun homeDueTall() {
    val env = ShotEnv()
    env.store.updateSettings { it.copy(finlabToken = "x".repeat(64)) }
    env.store.setRules(Rules(refMode = RefMode.MY_FILL_PRICE))
    realAccount(env, opening.copy(refPrice = 103.0))
    env.store.addPendingBuy(app.ladder.PendingBuy("p1", "2026-11-25", 100.0, 9_240.0))
    shoot("phone-home-due-tall.png") { LadderRoot(env.model) }
  }

  @Test @Config(sdk = [35], qualifiers = "w411dp-h1700dp-xhdpi", application = Application::class) fun accountTall() {
    val env = accountEnv()
    shoot("phone-account-tall.png") { LadderRoot(env.model, initial = Screen.ACCOUNT) }
  }

  @Test @Config(sdk = [35], qualifiers = "w411dp-h1700dp-xhdpi", application = Application::class) fun accountTradeSheetTall() {
    val env = accountEnv()
    compose.setContent { LadderAppTheme(darkTheme = false, dynamicColor = false) { AccountScreen(env.model, TradeDraft(TradeKind.ADD, Side.BUY, 721), onDraftConsumed = {}) } }
    compose.waitForIdle()
    capture("phone-account-trade-sheet-tall.png")
  }

  @Test @Config(sdk = [35], qualifiers = "w411dp-h1700dp-xhdpi", application = Application::class) fun accountTradeSheetWeekendTall() {
    val env = accountEnv()
    compose.setContent { LadderAppTheme(darkTheme = false, dynamicColor = false) { AccountScreen(env.model, TradeDraft(TradeKind.CUT, Side.SELL, 50), onDraftConsumed = {}) } }
    compose.waitForIdle()
    compose.onNodeWithTag("trade-date").performTextReplacement("2026-11-21")
    capture("phone-account-trade-sheet-cut-tall.png")
  }

  @Test @Config(sdk = [35], qualifiers = "w411dp-h1700dp-xhdpi", application = Application::class) fun historyTall() {
    val env = ShotEnv()
    env.store.updateSettings { it.copy(finlabToken = "x".repeat(64)) }
    shoot("phone-history-tall.png") { LadderRoot(env.model, initial = Screen.HISTORY) }
  }

  @Test @Config(sdk = [35], qualifiers = "w411dp-h1700dp-xhdpi", application = Application::class) fun settingsTall() {
    val env = ShotEnv()
    env.store.updateSettings { it.copy(finlabToken = "x".repeat(64)) }
    shoot("phone-settings-tall.png") { LadderRoot(env.model, initial = Screen.SETTINGS) }
  }

  @Test @Config(sdk = [35], qualifiers = "w411dp-h1700dp-xhdpi", application = Application::class) fun settingsGuardTall() {
    val env = ShotEnv()
    env.store.updateSettings { it.copy(finlabToken = "x".repeat(64)) }
    compose.setContent { LadderAppTheme(darkTheme = false, dynamicColor = false) { LadderRoot(env.model, initial = Screen.SETTINGS) } }
    compose.waitForIdle()
    compose.onNodeWithTag("settings-list").performScrollToNode(hasText("空頭時降持股", substring = true))
    capture("phone-settings-guard-tall.png")
  }

  @Test @Config(sdk = [35], qualifiers = "w411dp-h1700dp-xhdpi", application = Application::class) fun settingsAboutTall() {
    val env = ShotEnv()
    env.store.updateSettings { it.copy(finlabToken = "x".repeat(64)) }
    compose.setContent { LadderAppTheme(darkTheme = false, dynamicColor = false) { LadderRoot(env.model, initial = Screen.SETTINGS) } }
    compose.waitForIdle()
    compose.onNodeWithTag("settings-list").performScrollToNode(hasText("資料來源", substring = true))
    capture("phone-settings-about-tall.png")
  }

  private fun shoot(name: String, dark: Boolean = false, content: @Composable () -> Unit) {
    compose.setContent { LadderAppTheme(darkTheme = dark, dynamicColor = false) { content() } }
    capture(name)
  }

  private fun capture(name: String) {
    compose.waitForIdle()
    captureScreenRoboImage(File(System.getProperty("ladder.shots"), name).path)
  }
}
