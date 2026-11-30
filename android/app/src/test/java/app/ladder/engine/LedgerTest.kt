package app.ladder.engine

import app.ladder.Bar
import app.ladder.CashMove
import app.ladder.Opening
import app.ladder.RefMode
import app.ladder.Rules
import app.ladder.Side
import app.ladder.Trade
import app.ladder.TradeKind
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.double
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class LedgerTest {
  private val root = Json.parseToJsonElement(javaClass.classLoader!!.getResource("ledger_cases.json")!!.readText()).jsonObject
  private val bars = root["bars"]!!.jsonArray.map {
    val o = it.jsonObject
    val c = o.d("rawClose")
    Bar(o.s("date"), c, c, c)
  }

  @Test
  fun everyVectorCaseMatchesThePythonReference() {
    val cases = root["cases"]!!.jsonArray.map { it.jsonObject }
    assertTrue(cases.size >= 10)
    for (c in cases) {
      val name = c.s("name")
      val r = c["rules"]!!.jsonObject
      val rules = Rules(
        feeBuy = r.d("feeBuy"), feeSell = r.d("feeSell"), feeDiscount = r.d("feeDiscount"), minFee = r.d("minFee"),
        refMode = RefMode.valueOf(r.s("refMode")),
      )
      val o = c["opening"]!!.jsonObject
      val opening = Opening(o.s("date"), o.d("shares"), o.d("avgCost"), o.d("cash"), o.d("refPrice"))
      val trades = c["trades"]!!.jsonArray.map {
        val t = it.jsonObject
        Trade(
          id = t.s("id"), date = t.s("date"), side = Side.valueOf(t.s("side")), shares = t.d("shares"), price = t.d("price"),
          fee = t["fee"]!!.jsonPrimitive.doubleOrNull, tax = t["tax"]!!.jsonPrimitive.doubleOrNull,
          kind = TradeKind.valueOf(t.s("kind")), signalDate = t.s("signalDate"), signalClose = t.d("signalClose"),
        )
      }
      val moves = c["cashMoves"]!!.jsonArray.map { val m = it.jsonObject; CashMove(m.s("date"), m.d("amount"), m.s("note")) }
      if (c.containsKey("error")) {
        val e = assertThrows(name, LedgerException::class.java) { Ledger.position(opening, trades, moves, rules, bars) }
        assertEquals(name, c.s("error").replace("400.0 股", "400 股"), e.message)
        continue
      }
      val p = Ledger.position(opening, trades, moves, rules, bars)
      assertEquals("$name：投入本金＝期初＋淨入金", opening.shares * opening.avgCost + opening.cash + p.netDeposits, p.invested(), 1e-6)
      assertEquals("$name：總損益＝總資產−投入本金", p.shares * 100.0 + p.cash - p.invested(), p.totalPnl(100.0), 1e-6)
      val x = c["expect"]!!.jsonObject
      assertEquals("$name 股數", x.d("shares"), p.shares, 1e-9)
      assertEquals("$name 均價", x.d("avgCost"), p.avgCost, 1e-9)
      assertEquals("$name 成本", x.d("costBasis"), p.costBasis, 1e-6)
      assertEquals("$name 預備金", x.d("cash"), p.cash, 1e-6)
      assertEquals("$name 已實現", x.d("realizedPnl"), p.realizedPnl, 1e-6)
      assertEquals("$name 費用", x.d("feesPaid"), p.feesPaid, 1e-6)
      assertEquals("$name 淨入金", x.d("netDeposits"), p.netDeposits, 1e-6)
      assertEquals("$name 參考價", x.d("refPrice"), p.refPrice, 1e-9)
      assertEquals("$name 參考日", x.s("refDate"), p.refDate)
    }
  }

  @Test
  fun buyThenSellAtAverageCostByHand() {
    val rules = Rules(feeBuy = 0.001425, feeSell = 0.002425, minFee = 20.0)
    val trades = listOf(
      Trade("a", "2026-01-05", Side.BUY, 1000.0, 100.0, fee = 142.0, kind = TradeKind.MANUAL),
      Trade("b", "2026-02-05", Side.BUY, 1000.0, 80.0, fee = 114.0, kind = TradeKind.ADD, signalClose = 80.5),
      Trade("c", "2026-03-05", Side.SELL, 500.0, 120.0, fee = 85.0, tax = 60.0, kind = TradeKind.CUT, signalClose = 119.0),
    )
    val p = Ledger.position(Opening(cash = 200_000.0), trades, emptyList(), rules, emptyList())
    // 成本 100142 + 80114 = 180256，均價 90.128；賣 500 股沖 45064；已實現 60000 − 85 − 60 − 45064 = 14791
    assertEquals(1500.0, p.shares, 0.0)
    assertEquals(90.128, p.avgCost, 1e-9)
    assertEquals(14_791.0, p.realizedPnl, 1e-6)
    assertEquals(200_000.0 - 100_142.0 - 80_114.0 + 59_855.0, p.cash, 1e-6)
    assertEquals(119.0, p.refPrice, 0.0)
    assertEquals(1500.0 * 95.0 - 135_192.0, p.unrealizedPnl(95.0), 1e-6)
  }

  @Test
  fun positionFeedsTheEngineAccount() {
    val p = Ledger.position(Opening("2026-11-02", 400.0, 88.12, 40_000.0), emptyList(), emptyList(), Rules(), bars)
    val a = p.account()
    assertEquals(400.0, a.shares, 0.0)
    assertEquals(40_000.0, a.cash, 0.0)
    assertEquals(90.0, a.refPrice, 0.0)
    assertTrue(a.isSet)
  }

  private fun JsonObject.s(k: String) = (this[k] as JsonPrimitive).content
  private fun JsonObject.d(k: String) = (this[k] as JsonPrimitive).double
}
