package app.ladder.engine

import app.ladder.Account
import app.ladder.Bar
import app.ladder.RefMode
import app.ladder.Rules
import app.ladder.SimSetup
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Windows 版（Rust）跟 Android 同一份行情、同一組帳戶要算出同樣的下一步。期望值是 2026-11-30 用
 * `desktop\target\debug\ladder.exe next --bars docs\vectors\bars_0050_adj.json [--shares 721 --cash 30000 --ref 680]`
 * 印出來的（2026-11-30 起模擬帳戶改成「今天進場」試算、帳戶有填時參考價用策略的，期望值以 Android 為準、Windows 版逐項對；舊數字的算法仍用在 MY_FILL_PRICE。先 `cargo build -p ladder-cli` 重編，舊的 debug exe 會給沒對齊檔位的價；CLI 顯示到分、元、0.1%，容忍度照顯示精度）。模擬帳戶的持股 68.7%→82.2%／56.5%
 * 也跟 2026-11-27 TradingView 面板的 69%→82%／56% 一致。向量行情沒有 rawClose，兩邊都當成 ADJ＝真實價。
 */
class NextParityTest {
  private val bars: List<Bar> =
    Json.parseToJsonElement(javaClass.classLoader!!.getResource("bars_0050_adj.json")!!.readText()).jsonObject["bars"]!!.jsonArray.map {
      val o = it.jsonObject
      Bar(o["date"]!!.jsonPrimitive.content, o["open"]!!.jsonPrimitive.double, o["close"]!!.jsonPrimitive.double)
    }
  private val sim = SimSetup()
  private val rules = Rules()

  @Test
  fun entryTodayMatchesWindows() {
    val s = Engine.nextStep(bars, rules, sim, Account())
    assertEquals("2026-11-27", s.asOf)
    assertEquals(731.59, s.close, 0.005)
    val e = s.entry!!
    assertEquals(50_000.0, e.invest, 0.0)
    assertEquals(46L, e.shares)
    assertEquals(33_653.07, e.cost, 0.005)
    assertEquals(47.0, e.fee, 0.0)
    assertEquals(16_299.93, e.cashLeft, 0.005)
    assertEquals(0.6737, e.weight, 0.00005)
    assertEquals(0.6866, e.targetWeight, 0.00005)
    assertEquals(668.64, s.refPrice, 0.005)
    assertEquals(49_953.0, s.equity, 0.5)
    assertEquals(0.6737, s.weightNow, 0.00005)
    assertEquals(601.75, s.addPrice, 0.0)
    assertEquals(14L, s.addShares)
    assertEquals(8_149.97, s.addAmount, 0.005)
    assertEquals(0.8146, s.weightAfterAdd, 0.00005)
    assertEquals(802.40, s.cutPrice, 0.0)
    assertEquals(9L, s.cutShares)
    assertEquals(7_382.08, s.cutAmount, 0.005)
    assertEquals(0.5551, s.weightAfterCut, 0.00005)
    assertNull(s.due)
    assertNull(s.afterDue)
  }

  @Test
  fun entryNeverExceedsTargetBudgetIncludingFee() {
    val e = Engine.entryPlan(50_000.0, 0.6866, 731.59, rules)
    assertEquals(true, e.cost + e.fee <= 50_000.0 * 0.6866)
    assertEquals(true, (e.shares + 1) * 731.59 + Ledger.estFee((e.shares + 1) * 731.59, rules) > 50_000.0 * 0.6866)
    val none = Engine.entryPlan(500.0, 0.5, 731.59, rules)
    assertEquals(0L, none.shares)
    assertEquals(0.0, none.fee, 0.0)
    assertEquals(500.0, none.cashLeft, 0.0)
    assertEquals(0.0, none.weight, 0.0)
  }

  @Test
  fun simulatedPerformanceMatchesTradingViewPanel() {
    val r = Engine.simulate(bars, java.time.LocalDate.parse(sim.startDate), rules, sim)
    val start = bars.indexOfFirst { it.date >= sim.startDate }
    val p = Engine.performance(r.equity, bars.subList(start, bars.size), sim.capital, rules.feeBuy)
    // 2026-11-27 TradingView 面板：年化 +10.8%、最大回撤 −32.1%；一直抱著 +13.5%、−52.4%。
    val shown = String.format(java.util.Locale.ROOT, "%.1f %.1f %.1f %.1f", p.cagr * 100, p.maxDrawdown * 100, p.holdCagr * 100, p.holdMaxDrawdown * 100)
    assertEquals("10.8 -32.1 13.5 -52.4", shown)
  }

  @Test
  fun myAccountUsesStrategyReferenceNotMyPrice() {
    val s = Engine.nextStep(bars, rules, sim, Account(721.0, 30_000.0, 680.0, "2026-11-20"))
    assertEquals(668.64, s.refPrice, 0.005)
    assertEquals(557_475.0, s.equity, 0.5)
    assertEquals(0.9462, s.weightNow, 0.00005)
    assertEquals(601.75, s.addPrice, 0.0)
    assertEquals(25L, s.addShares)
    assertEquals(15_000.0, s.addAmount, 0.5)
    assertEquals(0.9677, s.weightAfterAdd, 0.00005)
    assertEquals(802.40, s.cutPrice, 0.0)
    assertEquals(144L, s.cutShares)
    assertEquals(115_706.08, s.cutAmount, 0.005)
    assertEquals(0.7609, s.weightAfterCut, 0.00005)
    assertNull(s.due)
    assertNull(s.entry)
    val other = Engine.nextStep(bars, rules, sim, Account(721.0, 30_000.0, 500.0, "2026-11-20"))
    assertEquals(s.addPrice, other.addPrice, 0.0)
    assertEquals(s.cutPrice, other.cutPrice, 0.0)
  }

  @Test
  fun myFillPriceModeKeepsLedgerReference() {
    val s = Engine.nextStep(bars, rules.copy(refMode = RefMode.MY_FILL_PRICE), sim, Account(721.0, 30_000.0, 680.0, "2026-11-20"))
    assertEquals(680.0, s.refPrice, 0.0)
    assertEquals(557_475.0, s.equity, 0.5)
    assertEquals(0.946, s.weightNow, 0.0005)
    assertEquals(612.00, s.addPrice, 0.0)
    assertEquals(25L, s.addShares)
    assertEquals(15_000.0, s.addAmount, 0.5)
    assertEquals(0.968, s.weightAfterAdd, 0.0005)
    assertEquals(816.00, s.cutPrice, 0.0)
    assertEquals(144L, s.cutShares)
    assertEquals(117_667.0, s.cutAmount, 0.5)
    assertEquals(0.762, s.weightAfterCut, 0.0005)
    assertNull(s.due)
  }

  private val realBars: List<Bar> = run {
    val k = 92.40 / bars.last().close
    bars.map { Bar(it.date, it.open, it.close, it.close * k) }
  }

  @Test
  fun entryAtRealPrice92_40MatchesWindows() {
    val s = Engine.nextStep(realBars, rules, sim, Account())
    val e = s.entry!!
    assertEquals(84.45, s.refPrice, 0.005)
    assertEquals(0.6866, e.targetWeight, 0.00005)
    assertEquals(371L, e.shares)
    assertEquals(34_280.40, e.cost, 0.005)
    assertEquals(48.0, e.fee, 0.0)
    assertEquals(15_671.60, e.cashLeft, 0.005)
    assertEquals(0.6863, e.weight, 0.00005)
    assertEquals(76.00, s.addPrice, 0.0)
    assertEquals(103L, s.addShares)
    assertEquals(7_835.80, s.addAmount, 0.005)
    assertEquals(0.8213, s.weightAfterAdd, 0.00005)
    assertEquals(101.35, s.cutPrice, 0.0)
    assertEquals(74L, s.cutShares)
    assertEquals(7_520.17, s.cutAmount, 0.005)
    assertEquals(0.5649, s.weightAfterCut, 0.00005)
  }

  @Test
  fun myAccountAtRealPrice92_40MatchesWindows() {
    val s = Engine.nextStep(realBars, rules, sim, Account(2374.0, 117_572.0, 500.0, "2026-11-20"))
    assertEquals(84.45, s.refPrice, 0.005)
    assertEquals(76.00, s.addPrice, 0.0)
    assertEquals(774L, s.addShares)
    assertEquals(58_786.0, s.addAmount, 0.5)
    assertEquals(0.8027, s.weightAfterAdd, 0.00005)
    assertEquals(101.35, s.cutPrice, 0.0)
    assertEquals(475L, s.cutShares)
    assertEquals(0.5376, s.weightAfterCut, 0.00005)
    assertEquals(0.6510, s.weightNow, 0.00005)
  }
}
