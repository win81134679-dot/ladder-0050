package app.ladder.engine

import app.ladder.Account
import app.ladder.Bar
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
 * 印出來的（先 `cargo build -p ladder-cli` 重編，舊的 debug exe 會給沒對齊檔位的價；CLI 顯示到分、元、0.1%，容忍度照顯示精度）。模擬帳戶的持股 68.7%→82.2%／56.5%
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
  fun simulatedAccountMatchesWindows() {
    val s = Engine.nextStep(bars, rules, sim, Account())
    assertEquals("2026-11-27", s.asOf)
    assertEquals(731.59, s.close, 0.005)
    assertEquals(668.64, s.refPrice, 0.005)
    assertEquals(349_804.0, s.equity, 0.5)
    assertEquals(0.687, s.weightNow, 0.0005)
    assertEquals(601.75, s.addPrice, 0.0)
    assertEquals(91L, s.addShares)
    assertEquals(54_816.0, s.addAmount, 0.5)
    assertEquals(0.822, s.weightAfterAdd, 0.0005)
    assertEquals(802.40, s.cutPrice, 0.0)
    assertEquals(66L, s.cutShares)
    assertEquals(52_684.0, s.cutAmount, 0.5)
    assertEquals(0.565, s.weightAfterCut, 0.0005)
    assertNull(s.due)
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
  fun myAccountMatchesWindows() {
    val s = Engine.nextStep(bars, rules, sim, Account(721.0, 30_000.0, 680.0, "2026-11-20"))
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
}
