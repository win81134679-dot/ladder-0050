package app.ladder.engine

import app.ladder.Action
import app.ladder.Bar
import app.ladder.Guard
import app.ladder.Rules
import app.ladder.SimSetup
import app.ladder.Contribution
import app.ladder.ContribPolicy
import app.ladder.SizeMode
import java.time.LocalDate
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EngineVectorTest {
  private fun resource(name: String): JsonObject {
    val text = javaClass.getResourceAsStream("/$name")!!.readBytes().toString(Charsets.UTF_8)
    return Json.parseToJsonElement(text).jsonObject
  }

  private val bars: List<Bar> by lazy {
    resource("bars_0050_adj.json")["bars"]!!.jsonArray.map {
      val o = it.jsonObject
      Bar(o["date"]!!.jsonPrimitive.content, o["open"]!!.jsonPrimitive.double, o["close"]!!.jsonPrimitive.double)
    }
  }

  private fun actionOf(label: String) = when (label) {
    "加碼" -> Action.ADD
    "減碼" -> Action.CUT
    "保護：降持股" -> Action.DERISK
    "保護結束：買回" -> Action.RESTORE
    "DEPOSIT" -> Action.DEPOSIT
    "CONTRIB_BUY" -> Action.CONTRIB_BUY
    else -> error("未知動作 $label")
  }

  private fun check(name: String) {
    val vec = resource("ladder_$name.json")
    val p = vec["params"]!!.jsonObject
    fun num(k: String, d: Double = 0.0) = p[k]?.jsonPrimitive?.double ?: d
    val rules = Rules(
      dropPct = num("x"),
      risePct = num("y"),
      addFrac = num("b"),
      cutFrac = num("u"),
      sizeMode = SizeMode.valueOf(p["sz"]!!.jsonPrimitive.content.uppercase()),
      guard = Guard.entries.first { it.gd == p["gd"]!!.jsonPrimitive.int },
      floorWeight = num("floor"),
      feeBuy = num("fee_buy"),
      feeSell = num("fee_sell"),
      cashRateYear = num("rate_year"),
    )
    val start = p["start"]!!.jsonPrimitive.content
    val contrib = p["contribution"]?.jsonObject?.let {
      Contribution(
        amount = it["amount"]!!.jsonPrimitive.double,
        dayOfMonth = it["day_of_month"]!!.jsonPrimitive.int,
        policy = ContribPolicy.valueOf(it["policy"]!!.jsonPrimitive.content),
      )
    } ?: Contribution()
    val sim = SimSetup(startDate = start, capital = num("e0"), initialWeight = num("w0"), contribution = contrib)
    val r = Engine.simulate(bars, LocalDate.parse(start), rules, sim)

    val want = vec["fills"]!!.jsonArray.map { it.jsonObject }
    assertEquals("$name 成交筆數", want.size, r.fills.size)
    for ((i, w) in want.withIndex()) {
      val f = r.fills[i]
      val tag = "$name 第 ${i + 1} 筆 ${w["date"]!!.jsonPrimitive.content}"
      assertEquals("$tag 訊號日", w["date"]!!.jsonPrimitive.content, f.date)
      assertEquals("$tag 動作", actionOf(w["action"]!!.jsonPrimitive.content), f.action)
      // 向量裡的訊號收盤是 Python round(c, 2) 的結果，所以拿同樣四捨五入到分的值比。
      assertEquals("$tag 訊號收盤", w["signal_close"]!!.jsonPrimitive.double, Math.rint(f.signalClose * 100) / 100, 1e-9)
      assertEquals("$tag 金額", w["amount"]!!.jsonPrimitive.int.toLong(), Math.rint(f.amount).toLong())
    }

    for (s in vec["samples"]!!.jsonArray.map { it.jsonObject }) {
      val i = s["bar"]!!.jsonPrimitive.int
      assertEquals("$name 第 $i 天資產", s["equity"]!!.jsonPrimitive.double, r.equity[i], 0.01)
      assertEquals("$name 第 $i 天持股比例", s["weight"]!!.jsonPrimitive.double, r.weight[i], 1e-9)
    }

    val fin = vec["final"]!!.jsonObject
    assertEquals("$name 天數", fin["bars"]!!.jsonPrimitive.int, r.equity.size)
    assertEquals("$name 期末資產", fin["equity"]!!.jsonPrimitive.double, r.equity.last(), 0.01)
    assertEquals("$name 期末持股比例", fin["weight"]!!.jsonPrimitive.double, r.weight.last(), 1e-9)

    val settled = r.fills.dropLast(1).filter { it.action != Action.DEPOSIT }.all { it.fillDate.isNotEmpty() && it.fillPrice > 0 }
    assertTrue("$name 已成交的筆都要有成交日與價", settled)
  }

  @Test fun default() = check("default")

  @Test fun noguardEq() = check("noguard_eq")

  @Test fun deriskCap() = check("derisk_cap")

  @Test fun fastWk() = check("fast_wk")

  @Test fun wkStop() = check("wk_stop")

  @Test fun contribKeepWeight() = check("contrib_keep")

  @Test fun contribAllCash() = check("contrib_allcash")
}
