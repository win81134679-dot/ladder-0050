package app.ladder.watch

import app.ladder.Action
import app.ladder.Bar
import app.ladder.Guard
import app.ladder.Opening
import app.ladder.Position
import app.ladder.Rules
import app.ladder.SimSetup
import app.ladder.quote.Quote
import app.ladder.quote.QuoteKind
import app.ladder.quote.QuoteSource
import app.ladder.testing.dueFill
import app.ladder.testing.step
import app.ladder.ui.Plan
import app.ladder.ui.ShotBars
import app.ladder.ui.plan
import app.ladder.watchlink.Tone
import java.time.Instant
import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WatchSummariesTest {
  private val nb = ' '

  /** 2026-11-30 週一台北 13:12:30；收盤資料到上週五 11-27。 */
  private val monday1312 = Instant.parse("2026-11-30T05:12:30Z")
  private val lastBar = Bar("2026-11-27", 731.0, 731.0, 92.40)
  private val position = Position(1277.0, 86.43, 110_371.0, 53_000.0, 0.0, 0.0, 0.0, 84.45, "2026-11-20")
  private val quote = Quote(91.80, Instant.parse("2026-11-30T05:12:00Z"), QuoteSource.FUGLE, QuoteKind.TRADE, LocalDate.parse("2026-11-30"))

  private fun realPlan(s: app.ladder.NextStep = step()) = Plan(s, real = true, position = position, sim = null, last = null, ledgerError = null)

  @Test fun `盤中：持股環用盤中價，卡片同時有距收盤與距盤中價`() {
    val w = WatchSummaries.build(realPlan(), Rules(), lastBar, quote, monday1312)
    assertEquals("2026-11-30T05:12:30Z", w.generatedAt)
    assertEquals("92.40", w.closeText)
    assertEquals("11-27${nb}收盤", w.asOfText)
    assertEquals("盤中${nb}91.80（富果${nb}13:12）", w.live!!.text)
    // 1277 股 × 91.80 ＝ 117,228.6，加預備金 53,000 ＝ 170,228.6，股票 68.9%。
    assertEquals(170_228.6, w.holdings.equity, 0.01)
    assertEquals(0.6887, w.holdings.weight, 0.0001)
    assertEquals("69%", w.holdings.weightText)
    assertEquals("約${nb}17.0${nb}萬", w.holdings.equityText)
    // 未實現損益＝市值 117,228.6 − 成本 110,371 ＝ 6,857.6，手錶只寫金額不寫 %。
    assertEquals(6_857.6, w.holdings.pnl!!, 0.01)
    assertEquals("未實現損益${nb}+6,858${nb}元", w.holdings.pnlText)
    // 6,857.6 ÷ 成本 110,371 ＝ 6.2%，手錶環中央的大字。
    assertEquals("+6.2%", w.holdings.pnlPctText)
    assertEquals("依盤中${nb}91.80（富果${nb}13:12）", w.holdings.basisText)
    assertEquals("依盤中${nb}91.80", w.holdings.basisShort)
    assertFalse(w.holdings.isEntryPlan)
    assertEquals("76.00${nb}以下", w.add.boundText)
    assertEquals("−17.7%", w.add.distCloseText)
    assertEquals("−17.2%", w.add.distLiveText)
    assertEquals("買 721${nb}股", w.add.actionText)
    assertEquals("持股${nb}69%${nb}→${nb}82%", w.add.weightText)
    assertEquals("101.35${nb}以上", w.cut.boundText)
    assertEquals("+9.7%", w.cut.distCloseText)
    assertEquals("+10.4%", w.cut.distLiveText)
    assertEquals("賣 519${nb}股", w.cut.actionText)
    assertEquals("空頭停止加碼：沒有觸發", w.guard!!.text)
    assertNull(w.due)
    assertNull(w.entry)
  }

  @Test fun `報價不是今天的（假日），不算今天的價`() {
    val holiday = quote.copy(date = LocalDate.parse("2026-11-27"))
    val w = WatchSummaries.build(realPlan(), Rules(), lastBar, holiday, monday1312)
    assertNull(w.live)
    assertNull(w.add.distLive)
    assertEquals("依${nb}11-27${nb}收盤", w.holdings.basisText)
    assertEquals(w.holdings.basisText, w.holdings.basisShort)
  }

  @Test fun `收盤後 FinLab 還沒出今天那根，手錶用今天的收盤；出了就換回 FinLab`() {
    val close = quote.copy(price = 92.10, at = Instant.parse("2026-11-30T05:30:00Z"))
    val evening = Instant.parse("2026-11-30T11:00:00Z")
    val w = WatchSummaries.build(realPlan(), Rules(), lastBar, close, evening)
    assertEquals("今天收盤${nb}92.10（富果）", w.live!!.text)
    assertTrue(w.live!!.closing)
    assertEquals("依今天收盤${nb}92.10", w.holdings.basisShort)
    assertEquals("依今天收盤${nb}92.10（富果）", w.holdings.basisText)
    val withToday = WatchSummaries.build(realPlan(), Rules(), Bar("2026-11-30", 92.0, 92.0, 92.10), close, evening)
    assertNull(withToday.live)
  }

  @Test fun `到價那天：橫幅寫下個交易日開盤買幾股，卡片換成成交後的價位`() {
    val after = step(addPrice = 68.20, addShares = 530, cutPrice = 91.00, cutShares = 588)
    val s = step(due = dueFill(Action.ADD, 55_000.0, 721.0)).copy(afterDue = after)
    val w = WatchSummaries.build(realPlan(s), Rules(), lastBar, null, Instant.parse("2026-11-27T10:00:00Z"))
    val d = w.due!!
    assertEquals("今天到加碼價", d.title)
    assertEquals(Tone.ADD, d.tone)
    assertEquals(721L, d.shares)
    // 11-27 是週五，下個交易日是週一 11-30。
    assertEquals("2026-11-30", d.fillDate)
    assertEquals("週一${nb}11-30 開盤買 721${nb}股", d.actionText)
    assertEquals("持股${nb}69%${nb}→${nb}82%", d.weightText)
    assertEquals("成交後的下次加碼", w.add.title)
    assertEquals("68.20", w.add.priceText)
    assertEquals("成交後的下次減碼", w.cut.title)
    assertEquals("91.00", w.cut.priceText)
  }

  @Test fun `保護與減碼賣出用不同顏色，保護觸發時加碼卡寫到價也不買`() {
    val derisk = WatchSummaries.build(realPlan(step(due = dueFill(Action.DERISK, -30_000.0, -300.0))), Rules(), lastBar, null, monday1312)
    assertEquals(Tone.GUARD, derisk.due!!.tone)
    assertEquals("今天保護觸發", derisk.due!!.title)
    val cut = WatchSummaries.build(realPlan(step(due = dueFill(Action.CUT, -30_000.0, -300.0))), Rules(), lastBar, null, monday1312)
    assertEquals(Tone.CUT, cut.due!!.tone)
    assertEquals("週二${nb}12-01 開盤賣 300${nb}股", WatchSummaries.build(realPlan(step(due = dueFill(Action.CUT, -30_000.0, -300.0)).copy(asOf = "2026-11-30")), Rules(), lastBar, null, monday1312).due!!.actionText)

    val g = WatchSummaries.build(realPlan(step(guardActive = true)), Rules(), lastBar, null, monday1312)
    assertTrue(g.add.blocked)
    assertEquals("保護中：到價也不買", g.add.actionText)
    assertNull(g.add.weightText)
    assertEquals("觸發中：收盤在 200 日均線下、均線下彎 → 到加碼價也不買，減碼照常", g.guard!!.text)
    assertTrue(g.guard!!.active)

    val broke = WatchSummaries.build(realPlan(step(addShares = 0, cutShares = 0)), Rules(guard = Guard.NONE), lastBar, null, monday1312)
    assertEquals("預備金不夠買 1 股", broke.add.actionText)
    assertEquals("沒有股票可賣", broke.cut.actionText)
    assertNull(broke.guard)
  }

  @Test fun `帳戶沒填：進場試算的股數跟 Windows 版同一組數字`() {
    val bars = ShotBars.bars
    val p = plan(bars, Rules(), SimSetup(), Opening(), emptyList(), emptyList())
    val w = WatchSummaries.build(p, Rules(), bars.last(), null, Instant.parse("2026-11-27T09:05:00Z"))
    assertTrue(w.holdings.isEntryPlan)
    assertEquals("69%", w.holdings.weightText)
    val e = w.entry!!
    assertEquals(371L, e.shares)
    assertEquals("今天進場（投入${nb}5.0${nb}萬）", e.title)
    assertEquals("週一${nb}11-30 開盤買 371${nb}股（約${nb}3.4${nb}萬）", e.actionText)
    assertEquals("76.00", w.add.priceText)
    assertEquals(103L, w.add.shares)
    assertEquals("101.35", w.cut.priceText)
    assertEquals(74L, w.cut.shares)
    assertNull(w.due)
  }
}
