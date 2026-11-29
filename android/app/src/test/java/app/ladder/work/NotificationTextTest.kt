package app.ladder.work

import app.ladder.Action
import app.ladder.quote.Quote
import app.ladder.quote.QuoteKind
import app.ladder.quote.QuoteSource
import app.ladder.testing.dueFill
import app.ladder.testing.step
import java.time.Instant
import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 期望字串照抄 docs/畫面.md〈通知文字〉與〈正本文字與一致性規則〉：
 * 「明天開盤」一律寫「下個交易日（週幾 月-日）開盤」，數字與單位之間是不換行空格（NB），括號金額＝股數×價格。
 * 星期照日曆算：2026-11-27 週五、11-30 週一、12-01 週二。
 */
class NotificationTextTest {
  private val NB = " "
  private val q1315 = Quote(75.80, Instant.parse("2026-11-30T05:15:00Z"), QuoteSource.FUGLE, QuoteKind.TRADE, LocalDate.parse("2026-11-30"))

  @Test fun `到加碼價`() {
    val s = step(close = 76.00, due = dueFill(Action.ADD, 55_000.0, 721.0, 0.69, 0.82))
    val c = NotificationText.due(s)!!
    assertEquals("0050 到加碼價", c.title)
    // 訊號日是週五，下個交易日是週一 11-30；721 × 76.00 ＝ 54,796 → 5.5 萬。
    assertEquals("今天收盤 76.00 ≤ 76.00。下個交易日（週一${NB}11-30）開盤買 721${NB}股（約${NB}5.5${NB}萬），持股${NB}69%${NB}→${NB}82%。", c.body)
  }

  @Test fun `到減碼價同形`() {
    val s = step(close = 101.40, due = dueFill(Action.CUT, -53_000.0, -519.4, 0.69, 0.56))
    val c = NotificationText.due(s)!!
    assertEquals("0050 到減碼價", c.title)
    // 519 × 101.40 ＝ 52,626.6 → 5.3 萬。
    assertEquals("今天收盤 101.40 ≥ 101.35。下個交易日（週一${NB}11-30）開盤賣 519${NB}股（約${NB}5.3${NB}萬），持股${NB}69%${NB}→${NB}56%。", c.body)
  }

  @Test fun `括號金額是顯示的股數乘收盤，不是預算`() {
    // 預算 3 萬，但 286 股 × 92.40 ＝ 26,426，寫 2.6 萬。
    val s = step(close = 92.40, due = dueFill(Action.ADD, 30_000.0, 286.0, 0.50, 0.60))
    assertTrue(NotificationText.due(s)!!.body.contains("286${NB}股（約${NB}2.6${NB}萬）"))
  }

  @Test fun `沒到價沒有通知`() = assertNull(NotificationText.due(step()))

  @Test fun `下個交易日週末跳到週一`() {
    assertEquals(LocalDate.parse("2026-11-30"), NotificationText.nextTradingDay(LocalDate.parse("2026-11-27")))
    assertEquals(LocalDate.parse("2026-11-30"), NotificationText.nextTradingDay(LocalDate.parse("2026-11-28")))
    assertEquals(LocalDate.parse("2026-11-30"), NotificationText.nextTradingDay(LocalDate.parse("2026-11-29")))
    assertEquals(LocalDate.parse("2026-12-01"), NotificationText.nextTradingDay(LocalDate.parse("2026-11-30")))
    assertEquals("下個交易日（週一${NB}11-30）開盤", NotificationText.nextOpen(LocalDate.parse("2026-11-27")))
    assertEquals("下個交易日（週二${NB}12-01）開盤", NotificationText.nextOpen(LocalDate.parse("2026-11-30")))
  }

  @Test fun `尾盤預警第一次與再提醒`() {
    val first = NotificationText.preClose(PreCloseSide.ADD, q1315, step(), repeat = false)
    assertEquals("0050 盤中已過加碼價", first.title)
    // 13:15 在週一，成交日是週二 12-01；721 × 現價 75.80 ＝ 54,651.8 → 5.5 萬。
    assertEquals("13:15 現價 75.80 ≤ 加碼價 76.00。收盤若仍在價下，下個交易日（週二${NB}12-01）開盤買 721${NB}股；要今天買就現在買 721${NB}股（約${NB}5.5${NB}萬）。", first.body)
    val again = NotificationText.preClose(PreCloseSide.ADD, q1315.copy(at = Instant.parse("2026-11-30T05:20:00Z")), step(), repeat = true)
    assertEquals("0050 盤中已過加碼價（再提醒）", again.title)
    assertEquals("13:20 現價 75.80 ≤ 加碼價 76.00。收盤若仍在價下，下個交易日（週二${NB}12-01）開盤買 721${NB}股；要今天買就現在買 721${NB}股（約${NB}5.5${NB}萬）。", again.body)
  }

  @Test fun `尾盤預警減碼`() {
    val c = NotificationText.preClose(PreCloseSide.CUT, q1315.copy(price = 101.50), step(), repeat = false)
    assertEquals("0050 盤中已過減碼價", c.title)
    assertEquals("13:15 現價 101.50 ≥ 減碼價 101.35。收盤若仍在價上，下個交易日（週二${NB}12-01）開盤賣 519${NB}股；要今天賣就現在賣 519${NB}股（約${NB}5.3${NB}萬）。", c.body)
  }

  @Test fun `每日摘要`() {
    assertEquals(
      "0050 收 92.40（+0.3%）。加碼價 76.00（−17.7%）、減碼價 101.35（+9.7%）。",
      NotificationText.daily(step(), previousClose = 92.12).body,
    )
  }

  @Test fun `更新失敗`() {
    assertEquals("FinLab 今天抓不到資料：token 無效。到 App 按更新再試。", NotificationText.fetchFailed("token 無效").body)
  }

  @Test fun `入金提醒也說下個交易日`() {
    assertTrue(NotificationText.depositReminder(10_000.0).body.contains("App 會算下個交易日開盤要買幾股"))
  }

  @Test fun `金額一萬以下寫元`() {
    assertEquals("3,200${NB}元", NotificationText.money(3_200.0))
    assertEquals("17.1${NB}萬", NotificationText.money(171_000.0))
  }
}
