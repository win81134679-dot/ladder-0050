package app.ladder.ui

import android.app.Application
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import app.ladder.Opening
import app.ladder.quote.Quote
import app.ladder.quote.QuoteKind
import app.ladder.quote.QuoteSource
import app.ladder.testing.MutableClock
import java.time.Instant
import java.time.LocalDate
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 盤中即時持倉：週一 2026-11-30 13:12（台北），日 K 到 11-27 收盤 92.40，帳戶 1,000 股＋預備金 5 萬。
 * 持股環與持倉卡用盤中價，加碼／減碼卡一律照收盤。
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-xhdpi", application = Application::class)
class LiveValuationTest {
  @get:Rule val compose = createComposeRule()

  private val NB = Fmt.NB
  private val midday = Instant.parse("2026-11-30T05:12:00Z")

  private fun quote(price: Double, date: String = "2026-11-30") = Quote(price, midday, QuoteSource.FUGLE, QuoteKind.TRADE, LocalDate.parse(date))

  private fun env(now: Instant = midday, quote: Quote? = quote(88.0)) =
    ShotEnv(MutableClock(now), quote = quote).also {
      it.store.updateSettings { s -> s.copy(finlabToken = "x".repeat(64)) }
      it.store.setOpening(Opening("2026-11-01", 1000.0, 80.0, 50_000.0, 100.0))
    }

  private fun tagText(tag: String): String {
    fun collect(n: androidx.compose.ui.semantics.SemanticsNode): String =
      (n.config.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text }.orEmpty()) + n.children.joinToString("|") { collect(it) }
    return collect(compose.onNodeWithTag(tag).fetchSemanticsNode())
  }

  private fun showHome(env: ShotEnv) {
    compose.setContent { LadderAppTheme(darkTheme = false, dynamicColor = false) { HomeScreen(env.model, onRecord = {}, onOpenSettings = {}, onOpenAccount = {}) } }
    compose.waitForIdle()
  }

  @Test fun `盤中首頁持股環與總資產用盤中價，小字寫來源與時間`() {
    showHome(env())
    // 88.00×1000＝88,000；總資產 138,000；持股 63.8%。
    assertEquals("依盤中${NB}88.00（富果${NB}13:12）", tagText("valuation-note"))
    compose.onNodeWithText("股票${NB}64%｜預備金${NB}36%").assertExists()
    compose.onNodeWithText("總資產${NB}約${NB}13.8${NB}萬").assertExists()
  }

  @Test fun `收盤後 FinLab 還沒出今天那根，首頁用富果今天的收盤，不跳回上個交易日`() {
    val close = Quote(90.0, Instant.parse("2026-11-30T05:30:00Z"), QuoteSource.FUGLE, QuoteKind.TRADE, LocalDate.parse("2026-11-30"))
    showHome(env(now = Instant.parse("2026-11-30T09:05:00Z"), quote = close))
    assertEquals("依今天收盤${NB}90.00（富果）", tagText("valuation-note"))
    // 90.00×1000＝90,000；總資產 140,000；持股 64.3%。
    compose.onNodeWithText("股票${NB}64%｜預備金${NB}36%").assertExists()
    compose.onNodeWithText("總資產${NB}約${NB}14.0${NB}萬").assertExists()
    compose.onNodeWithText("今天收盤${NB}90.00（富果）").assertExists()
  }

  @Test fun `盤中沒拿到價時退回收盤`() {
    showHome(env(quote = null))
    assertEquals("依${NB}11-27${NB}收盤", tagText("valuation-note"))
  }

  @Test fun `加碼與減碼卡不受盤中價影響，盤中價更新後環才變`() {
    val env = env(quote = null)
    showHome(env)
    val add = tagText("level-add")
    val cut = tagText("level-cut")
    val ring = tagText("valuation-note")

    env.quote = quote(88.0)
    env.model.refreshQuote()
    compose.waitForIdle()

    assertNotEquals(ring, tagText("valuation-note"))
    assertEquals(add, tagText("level-add"))
    assertEquals(cut, tagText("level-cut"))
  }

  @Test fun `帳戶頁持倉卡用盤中價：市值、未實現損益、總資產、持股比例`() {
    val env = env()
    compose.setContent { LadderAppTheme(darkTheme = false, dynamicColor = false) { AccountScreen(env.model, null, onDraftConsumed = {}) } }
    compose.waitForIdle()
    env.model.refreshQuote()
    compose.waitForIdle()

    assertEquals("依盤中${NB}88.00（富果${NB}13:12）", tagText("valuation-note"))
    compose.onNodeWithText("市值（盤中${NB}88.00）").assertExists()
    compose.onNodeWithText("88,000").assertExists()
    compose.onNodeWithText("138,000").assertExists()
    // 成本 1000×80＝80,000，未實現 +8,000（+10.0%）。
    compose.onNodeWithText("+8,000（+10.0%）").assertExists()
    compose.onNodeWithText("64%").assertExists()
  }

  @Test fun `帳戶頁收盤後仍標收盤`() {
    val env = env(now = Instant.parse("2026-11-30T09:05:00Z"))
    compose.setContent { LadderAppTheme(darkTheme = false, dynamicColor = false) { AccountScreen(env.model, null, onDraftConsumed = {}) } }
    compose.waitForIdle()
    compose.onNodeWithText("市值（收盤${NB}92.40）").assertExists()
    compose.onNodeWithText("92,400").assertExists()
  }

  @Test fun `前景盤中每 60 秒抓一次，離開前景（取消）就停`() = runTest {
    val env = env(quote = quote(88.0))
    val job = launch { env.model.pollQuote() }
    runCurrent()
    assertEquals(1, env.quoteCalls)
    advanceTimeBy(60_000)
    runCurrent()
    assertEquals(2, env.quoteCalls)
    advanceTimeBy(59_000)
    runCurrent()
    assertEquals(2, env.quoteCalls)
    job.cancel()
    advanceTimeBy(300_000)
    runCurrent()
    assertEquals(2, env.quoteCalls)
  }

  @Test fun `開盤前輪詢不打 API`() = runTest {
    assertEquals(0, pollCalls(Instant.parse("2026-11-30T00:30:00Z")))
  }

  @Test fun `收盤後只問一次今天的收盤價（不會再變），不每分鐘打 API`() = runTest {
    assertEquals(1, pollCalls(Instant.parse("2026-11-30T09:05:00Z")))
  }

  private fun kotlinx.coroutines.test.TestScope.pollCalls(now: Instant): Int {
    val env = env(now = now)
    val job = launch { env.model.pollQuote() }
    runCurrent()
    advanceTimeBy(180_000)
    runCurrent()
    job.cancel()
    return env.quoteCalls
  }
}
