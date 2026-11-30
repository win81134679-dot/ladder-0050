package app.ladder.ui

import android.app.Application
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import app.ladder.CashMove
import app.ladder.ContribPolicy
import app.ladder.Opening
import app.ladder.RefMode
import app.ladder.Rules
import app.ladder.Side
import app.ladder.Trade
import app.ladder.TradeKind
import app.ladder.engine.Engine
import java.time.Instant
import kotlin.math.floor
import kotlin.math.roundToLong
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 從畫面操作，斷言使用者看得到的字與 Store 裡存下的東西。行情是 docs/vectors 的 0050，最後收盤 92.40，測試時鐘是 2026-11-27（週五）17:05。
 * 數字與單位之間是不換行空格（NB）；星期照日曆算：11-21 週六、11-27 週五、11-30 週一、12-01 週二。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-xhdpi", application = Application::class)
class ScreenBehaviorTest {
  @get:Rule val compose = createComposeRule()

  private val close = ShotBars.LAST_CLOSE
  private val NB = " "

  private fun env(opening: Opening = Opening("2026-11-01", 1000.0, 80.0, 50_000.0, 100.0)) = ShotEnv().also {
    it.store.updateSettings { s -> s.copy(finlabToken = "x".repeat(64)) }
    it.store.setOpening(opening)
  }

  /** 期初的參考價只在「參考價用：我的成交價」才算數；預設模式用策略的參考價。 */
  private fun envMyPrice(opening: Opening = Opening("2026-11-01", 1000.0, 80.0, 50_000.0, 100.0)) =
    env(opening).also { it.store.setRules(Rules(refMode = RefMode.MY_FILL_PRICE)) }

  private fun envUnset() = ShotEnv().also { it.store.updateSettings { s -> s.copy(finlabToken = "x".repeat(64)) } }

  private fun showAccount(env: ShotEnv) {
    compose.setContent { LadderAppTheme(darkTheme = false, dynamicColor = false) { AccountScreen(env.model, null, onDraftConsumed = {}) } }
    compose.waitForIdle()
  }

  private fun textOf(matcher: SemanticsMatcher): String =
    compose.onNode(matcher).fetchSemanticsNode().config.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text }.orEmpty()

  @Test fun `記一筆成交送出後持倉變了`() {
    val env = env()
    showAccount(env)
    compose.onNodeWithText("1,000${NB}股").assertExists()

    compose.onNodeWithText("記一筆成交").performClick()
    compose.onNodeWithTag("trade-shares").performTextInput("100")
    compose.onNodeWithTag("trade-price").performTextInput("90")
    compose.onNodeWithTag("sheet-save").performClick()
    compose.waitForIdle()

    val t = env.store.trades.value.single()
    assertEquals(Side.BUY, t.side)
    assertEquals(100.0, t.shares, 0.0)
    assertEquals(90.0, t.price, 0.0)
    assertEquals("2026-11-27", t.date)
    compose.onNodeWithText("1,100${NB}股").assertExists()
    // 9,000 元的買進手續費照牌告估 floor(9000×0.1425%)＝12 元，預備金 50,000 − 9,012。
    compose.onNodeWithText("40,988").assertExists()
  }

  @Test fun `成交價預設空白、提示今收，沒填不能送出`() {
    showAccount(env())
    compose.onNodeWithText("記一筆成交").performClick()
    compose.onNodeWithTag("trade-shares").performTextInput("100")
    compose.waitForIdle()

    assertEquals("", compose.onNodeWithTag("trade-price").fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
    compose.onNodeWithText("實際成交價（今收${NB}92.40）").assertExists()
    compose.onNodeWithTag("sheet-save").assertIsNotEnabled()
  }

  @Test fun `類型決定買賣，選減碼就是賣、買賣鈕鎖住`() {
    val env = env()
    showAccount(env)
    compose.onNodeWithText("記一筆成交").performClick()
    compose.onNodeWithText("減碼").performClick()
    compose.onNodeWithTag("trade-shares").performTextInput("10")
    compose.onNodeWithTag("trade-price").performTextInput("95")
    compose.waitForIdle()

    compose.onNodeWithText("買進").assertIsNotEnabled()
    compose.onNodeWithText("賣出").assertIsNotEnabled()
    compose.onNodeWithTag("sheet-save").performClick()
    compose.waitForIdle()
    assertEquals(Side.SELL, env.store.trades.value.single().side)
  }

  @Test fun `類型換成加碼，買賣跟著變回買`() {
    val env = env()
    showAccount(env)
    compose.onNodeWithText("記一筆成交").performClick()
    compose.onNodeWithText("減碼").performClick()
    compose.onNodeWithText("加碼").performClick()
    compose.onNodeWithTag("trade-shares").performTextInput("10")
    compose.onNodeWithTag("trade-price").performTextInput("90")
    compose.onNodeWithTag("sheet-save").performClick()
    compose.waitForIdle()
    assertEquals(Side.BUY, env.store.trades.value.single().side)
  }

  @Test fun `只有自己決定能自己選買賣`() {
    val env = env()
    showAccount(env)
    compose.onNodeWithText("記一筆成交").performClick()
    compose.onNodeWithText("賣出").performClick()
    compose.onNodeWithTag("trade-shares").performTextInput("10")
    compose.onNodeWithTag("trade-price").performTextInput("95")
    compose.onNodeWithTag("sheet-save").performClick()
    compose.waitForIdle()

    val t = env.store.trades.value.single()
    assertEquals(TradeKind.MANUAL, t.kind)
    assertEquals(Side.SELL, t.side)
  }

  @Test fun `週末日期提示不是交易日但不擋`() {
    val env = env()
    showAccount(env)
    compose.onNodeWithText("記一筆成交").performClick()
    compose.onNodeWithTag("trade-date").performTextReplacement("2026-11-21")
    compose.onNodeWithTag("trade-shares").performTextInput("10")
    compose.onNodeWithTag("trade-price").performTextInput("90")
    compose.waitForIdle()
    compose.onNodeWithText("11-21 是週六，不是交易日；確定嗎？").assertExists()

    compose.onNodeWithTag("sheet-save").performClick()
    compose.waitForIdle()
    assertEquals("2026-11-21", env.store.trades.value.single().date)
  }

  @Test fun `平日日期沒有週末提示`() {
    showAccount(env())
    compose.onNodeWithText("記一筆成交").performClick()
    compose.onNodeWithTag("trade-date").performTextReplacement("2026-11-25")
    compose.waitForIdle()
    compose.onNodeWithText("是週", substring = true).assertDoesNotExist()
  }

  @Test fun `賣超過持股顯示原因而且不存`() {
    val env = env()
    showAccount(env)
    compose.onNodeWithText("記一筆成交").performClick()
    compose.onNodeWithText("賣出").performClick()
    compose.onNodeWithTag("trade-shares").performTextInput("5000")
    compose.onNodeWithTag("trade-price").performTextInput("90")
    compose.waitForIdle()

    compose.onNodeWithText("但只有 1000${NB}股", substring = true).assertExists()
    compose.onNodeWithTag("sheet-save").assertIsNotEnabled()
    compose.onNodeWithTag("sheet-save").performClick()
    compose.waitForIdle()
    assertTrue(env.store.trades.value.isEmpty())
    compose.onNodeWithText("1,000${NB}股").assertExists()
  }

  @Test fun `左滑刪除後按復原，那筆回來`() {
    val env = env()
    val trade = Trade("d1", "2026-11-20", Side.BUY, 10.0, 90.0, kind = TradeKind.MANUAL)
    env.store.upsertTrade(trade)
    showAccount(env)

    // 不讓測試時鐘自己跑完：snackbar 的 10 秒會被一口氣快轉掉，「復原」就按不到了。
    compose.mainClock.autoAdvance = false
    compose.onNodeWithTag("trade-d1").performTouchInput { swipeLeft() }
    compose.mainClock.advanceTimeBy(2_000)
    assertTrue("左滑後刪掉", env.store.trades.value.isEmpty())

    compose.onNodeWithText("復原").performClick()
    compose.mainClock.advanceTimeBy(1_000)
    compose.waitForIdle()
    assertEquals(listOf(trade), env.store.trades.value)
  }

  @Test fun `成交簿收付欄買進是負、賣出是正，都含費`() {
    val rules = Rules()
    // 買 100 股 @90：9,000＋手續費 floor(9000×0.1425%)＝12，付出 9,012。
    val buy = Trade("b", "2026-11-20", Side.BUY, 100.0, 90.0, kind = TradeKind.MANUAL)
    assertEquals(-9_012.0, tradeCashFlow(buy, rules), 0.0)
    // 賣 50 股 @92.80：4,640，手續費 floor(6.612)＝6，稅 floor(4640×(0.2425%−0.1425%))＝4，收到 4,630。
    val sell = Trade("s", "2026-11-26", Side.SELL, 50.0, 92.80, kind = TradeKind.MANUAL)
    assertEquals(4_630.0, tradeCashFlow(sell, rules), 0.0)
    // 對帳單上的實付金額優先：4,640 − 20 − 10。
    assertEquals(4_610.0, tradeCashFlow(sell.copy(fee = 20.0, tax = 10.0), rules), 0.0)
  }

  @Test fun `帳戶頁成交列寫收付含費，持倉卡寫完整數字`() {
    val env = env()
    env.store.upsertTrade(Trade("b", "2026-11-20", Side.BUY, 100.0, 90.0, kind = TradeKind.MANUAL))
    showAccount(env)
    // 市值 1,100 股 × 92.40 ＝ 101,640；預備金 50,000 − 9,012 ＝ 40,988；總資產 142,628：都不用「萬」。
    compose.onNodeWithText("101,640").assertExists()
    compose.onNodeWithText("142,628").assertExists()
    compose.onNodeWithTag("account-list").performScrollToNode(hasText("收付（含費）", substring = true))
    compose.onNodeWithText("收付（含費）${NB}−9,012").assertExists()
  }

  @Test fun `入金預覽股數等於金額乘持股比例除以收盤，其餘扣掉預估手續費`() {
    val env = env()
    compose.setContent { LadderAppTheme(darkTheme = false, dynamicColor = false) { AccountScreen(env.model, null, onDraftConsumed = {}, initialSheet = AccountSheet.Deposit) } }
    compose.waitForIdle()
    compose.onNodeWithTag("deposit-amount").performTextInput("20000")
    compose.waitForIdle()

    val weight = 1000 * close / (1000 * close + 50_000)
    val expected = (20_000 * weight / close).roundToLong()
    // 買進手續費照牌告 0.1425% 無條件捨去（下限 1 元）；其餘＝金額−股數×收盤−預估費。
    val buy = expected * close
    val fee = maxOf(1.0, floor(buy * 0.001425))
    val rest = String.format(java.util.Locale.US, "%,d", (20_000 - buy - fee).roundToLong())
    compose.onNodeWithText(Fmt.keep("開盤買 $expected${NB}股"), substring = true).assertExists()
    compose.onNodeWithText(Fmt.keep("其餘${NB}$rest${NB}進預備金"), substring = true).assertExists()
    compose.onNodeWithTag("deposit-shares").assert(hasText(expected.toString()))
    // 金額欄顯示千分位，欄位裡存的還是 20000。
    compose.onNodeWithTag("deposit-amount").assert(hasText("20,000"))

    compose.onNodeWithText("確認").performClick()
    compose.waitForIdle()
    assertEquals(listOf(CashMove("2026-11-27", 20_000.0, "")), env.store.cashMoves.value)
    assertEquals(expected.toDouble(), env.store.pendingBuys.value.single().shares, 0.0)
  }

  @Test fun `入金股數加手續費超過金額時少買一股，預備金不會變負`() {
    // 金額 9,245：100 股 × 92.40 ＝ 9,240，再加手續費 13 就超過，所以只買 99 股。
    val s = depositSplit(9_245.0, ContribPolicy.KEEP_WEIGHT, 1.0, 0.5, false, 92.40, Rules())
    assertEquals(99L, s.shares)
    assertTrue(s.toCash >= 0)
    assertEquals(9_245.0 - 99 * 92.40 - s.fee, s.toCash, 1e-9)
  }

  @Test fun `入金待買從首頁記成「入金買進」後清掉`() {
    val env = env()
    env.store.addCashMove(CashMove("2026-11-27", 20_000.0))
    env.store.addPendingBuy(app.ladder.PendingBuy("p1", "2026-11-27", 140.0, 140 * close))
    compose.setContent { LadderAppTheme(darkTheme = false, dynamicColor = false) { LadderRoot(env.model) } }
    compose.waitForIdle()
    // 入金日是週五，下個交易日是週一 11-30。
    compose.onNodeWithText(Fmt.keep("入金待買：下個交易日（週一${NB}11-30）開盤買 140${NB}股")).assertExists()

    compose.onNodeWithText("我買了，記一筆").performClick()
    compose.waitForIdle()
    compose.onNodeWithTag("trade-shares").assert(hasText("140"))
    compose.onNodeWithTag("trade-price").performTextInput("92.5")
    compose.onNodeWithTag("sheet-save").performClick()
    compose.waitForIdle()

    val t = env.store.trades.value.single()
    assertEquals(TradeKind.CONTRIB_BUY, t.kind)
    assertEquals(140.0, t.shares, 0.0)
    assertTrue(env.store.pendingBuys.value.isEmpty())
  }

  @Test fun `入金待買到了成交日當天還是待買，過了才改成還沒買`() {
    val env = env()
    env.store.addPendingBuy(app.ladder.PendingBuy("p1", "2026-11-27", 140.0, 140 * close))
    // 週一 11-30 11:00（台北）：成交日就是今天，還在待買。
    env.clock.now = Instant.parse("2026-11-30T03:00:00Z")
    compose.setContent { LadderAppTheme(darkTheme = false, dynamicColor = false) { LadderRoot(env.model) } }
    compose.waitForIdle()
    compose.onNodeWithText(Fmt.keep("入金待買："), substring = true).assertExists()
  }

  @Test fun `入金待買過了下個交易日還沒記，橫幅改成還沒買`() {
    val env = env()
    env.store.addPendingBuy(app.ladder.PendingBuy("p1", "2026-11-27", 140.0, 140 * close))
    // 週二 12-01：週一 11-30 已經過了。
    env.clock.now = Instant.parse("2026-12-01T03:00:00Z")
    compose.setContent { LadderAppTheme(darkTheme = false, dynamicColor = false) { LadderRoot(env.model) } }
    compose.waitForIdle()
    compose.onNodeWithText(Fmt.keep("11-27 入金，還沒買 140${NB}股")).assertExists()
    compose.onNodeWithText(Fmt.keep("入金待買："), substring = true).assertDoesNotExist()
  }

  @Test fun `到價橫幅寫下個交易日，括號金額是股數乘收盤`() {
    // 參考價 103：收盤 92.40 ≤ 103 × 0.9 ＝ 92.70，今天到加碼價。
    val env = envMyPrice(Opening("2026-11-01", 1277.0, 86.43, 53_000.0, 103.0))
    compose.setContent { LadderAppTheme(darkTheme = false, dynamicColor = false) { LadderRoot(env.model) } }
    compose.waitForIdle()

    val line = textOf(hasText(Fmt.keep("開盤買"), substring = true) and hasText(Fmt.keep("下個交易日（週一${NB}11-30）開盤"), substring = true)).replace("⁠", "")
    val m = Regex("買 ([\\d,]+)$NB" + "股（約$NB([\\d.]+)$NB" + "萬）").find(line)
    assertTrue("橫幅文字：$line", m != null)
    val shares = m!!.groupValues[1].replace(",", "").toLong()
    assertEquals(String.format(java.util.Locale.US, "%.1f", shares * close / 10_000), m.groupValues[2])
  }

  @Test fun `首頁卡片的百分比標距收盤，還沒到價的卡片不寫會寫錯的日期`() {
    val env = envMyPrice()
    compose.setContent { LadderAppTheme(darkTheme = false, dynamicColor = false) { LadderRoot(env.model) } }
    compose.waitForIdle()
    // 參考價 100：加碼價 90.00，距收盤 90.00/92.40−1 ＝ −2.6%。
    compose.onNodeWithText("距收盤${NB}−2.6%").assertExists()
    compose.onNodeWithText(Fmt.keep("→ 到價後，下個交易日開盤買"), substring = true).assertExists()
  }

  @Test fun `設定改跌幾趴加碼，首頁的加碼價跟著變`() {
    val env = envMyPrice()
    compose.setContent { LadderAppTheme(darkTheme = false, dynamicColor = false) { LadderRoot(env.model) } }
    compose.waitForIdle()
    // 參考價 100：跌 10% 加碼＝90.00。
    compose.onNodeWithText("收盤${NB}90.00${NB}以下", substring = true).assertExists()

    compose.onNodeWithText("設定").performClick()
    compose.waitForIdle()
    compose.onNodeWithTag("rule-drop").performTextReplacement("20")
    compose.waitForIdle()
    assertEquals(0.20, env.store.rules.value.dropPct, 1e-12)

    compose.onNodeWithText("下一步").performClick()
    compose.waitForIdle()
    compose.onNodeWithText("收盤${NB}80.00${NB}以下", substring = true).assertExists()
    compose.onNodeWithText("收盤${NB}90.00${NB}以下", substring = true).assertDoesNotExist()
  }

  @Test fun `帳戶沒填，首頁是今天進場的試算，按我照這個進場了只開記成交表單、不動期初`() {
    val env = envUnset()
    compose.setContent { LadderAppTheme(darkTheme = false, dynamicColor = false) { LadderRoot(env.model) } }
    compose.waitForIdle()
    val e = Engine.nextStep(ShotBars.bars, env.store.rules.value, env.store.sim.value, app.ladder.Account()).entry!!
    compose.onNodeWithTag("entry-card").assertExists()
    compose.onNodeWithText(Fmt.keep("下個交易日（週一${NB}11-30）開盤買 ${Fmt.sh(e.shares)}"), substring = true).assertExists()
    compose.onNodeWithText("投入金額到設定〈模擬帳戶〉改。").assertExists()
    assertEquals(Opening(), env.store.opening.value)

    compose.onNodeWithTag("entry-confirm").performScrollTo().performClick()
    compose.waitForIdle()
    assertEquals("按下去還沒送出，期初不能動", Opening(), env.store.opening.value)
    compose.onNodeWithText(Fmt.keep("送出後期初設成${NB}11-27、預備金${NB}5.0${NB}萬"), substring = true).assertExists()
    assertEquals(e.shares.toString(), compose.onNodeWithTag("trade-shares").fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
    assertEquals("", compose.onNodeWithTag("trade-price").fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
  }

  @Test fun `按我照這個進場了再取消表單，期初跟成交都沒變、進場卡還在`() {
    val env = envUnset()
    compose.setContent { LadderAppTheme(darkTheme = false, dynamicColor = false) { LadderRoot(env.model) } }
    compose.waitForIdle()
    compose.onNodeWithTag("entry-confirm").performScrollTo().performClick()
    compose.waitForIdle()
    compose.onNodeWithText("取消").performClick()
    compose.waitForIdle()
    assertEquals(Opening(), env.store.opening.value)
    assertTrue(env.store.trades.value.isEmpty())

    compose.onNodeWithText("下一步").performClick()
    compose.waitForIdle()
    compose.onNodeWithTag("entry-card").assertExists()
  }

  @Test fun `按我照這個進場了、送出成交，期初與成交一起存好，進場卡消失`() {
    val env = envUnset()
    compose.setContent { LadderAppTheme(darkTheme = false, dynamicColor = false) { LadderRoot(env.model) } }
    compose.waitForIdle()
    val e = Engine.nextStep(ShotBars.bars, env.store.rules.value, env.store.sim.value, app.ladder.Account()).entry!!
    compose.onNodeWithTag("entry-confirm").performScrollTo().performClick()
    compose.waitForIdle()
    compose.onNodeWithTag("trade-price").performTextReplacement("92.4")
    compose.waitForIdle()
    compose.onNodeWithTag("sheet-save").performClick()
    compose.waitForIdle()
    assertEquals(Opening("2026-11-27", 0.0, 0.0, 50_000.0, 0.0), env.store.opening.value)
    val t = env.store.trades.value.single()
    assertEquals(TradeKind.CONTRIB_BUY, t.kind)
    assertEquals(e.shares.toDouble(), t.shares, 0.0)

    compose.onNodeWithText("下一步").performClick()
    compose.waitForIdle()
    compose.onNodeWithTag("entry-card").assertDoesNotExist()
  }

  @Test fun `清除期初：沒成交就直接清，首頁的進場卡回來`() {
    val env = envUnset()
    env.store.setOpening(Opening("2026-11-27", 0.0, 0.0, 50_000.0, 0.0))
    compose.setContent { LadderAppTheme(darkTheme = false, dynamicColor = false) { LadderRoot(env.model, initial = Screen.ACCOUNT) } }
    compose.waitForIdle()
    compose.onNodeWithText("期初持倉").performClick()
    compose.waitForIdle()
    compose.onNodeWithText("清除期初").performClick()
    compose.waitForIdle()
    assertEquals(Opening(), env.store.opening.value)

    compose.onNodeWithText("下一步").performClick()
    compose.waitForIdle()
    compose.onNodeWithTag("entry-card").assertExists()
  }

  @Test fun `清除期初：有成交時先問，取消不動、確定只清期初`() {
    val env = envUnset()
    val opening = Opening("2026-11-27", 0.0, 0.0, 50_000.0, 0.0)
    env.store.setOpening(opening)
    env.store.upsertTrade(Trade("t1", "2026-11-27", Side.BUY, 100.0, 92.0, kind = TradeKind.CONTRIB_BUY))
    compose.setContent { LadderAppTheme(darkTheme = false, dynamicColor = false) { LadderRoot(env.model, initial = Screen.ACCOUNT) } }
    compose.waitForIdle()
    compose.onNodeWithText("期初持倉").performClick()
    compose.waitForIdle()
    compose.onNodeWithText("清除期初").performClick()
    compose.waitForIdle()
    compose.onNodeWithText("成交簿還有 1 筆，只清期初？", substring = true).assertExists()
    assertEquals("還沒按確定", opening, env.store.opening.value)

    compose.onNodeWithTag("clear-opening-cancel").performClick()
    compose.waitForIdle()
    assertEquals(opening, env.store.opening.value)

    compose.onNodeWithText("清除期初").performClick()
    compose.waitForIdle()
    compose.onNodeWithTag("clear-opening-confirm").performClick()
    compose.waitForIdle()
    assertEquals(Opening(), env.store.opening.value)
    assertEquals(1, env.store.trades.value.size)
  }

  @Test fun `帳戶有填就沒有進場卡，距上次寫訊號`() {
    val env = env()
    compose.setContent { LadderAppTheme(darkTheme = false, dynamicColor = false) { LadderRoot(env.model) } }
    compose.waitForIdle()
    compose.onNodeWithTag("entry-card").assertDoesNotExist()
    compose.onNodeWithText("距上次訊號", substring = true).assertExists()
  }

  @Test fun `期初的參考價欄只在我的成交價模式顯示`() {
    val env = env()
    compose.setContent { LadderAppTheme(darkTheme = false, dynamicColor = false) { AccountScreen(env.model, null, onDraftConsumed = {}, initialSheet = AccountSheet.Opening) } }
    compose.waitForIdle()
    compose.onNodeWithText("參考價").assertDoesNotExist()
    env.store.setRules(Rules(refMode = RefMode.MY_FILL_PRICE))
    compose.waitForIdle()
    compose.onNodeWithText("參考價").assertExists()
  }
}
