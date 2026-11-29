package app.ladder.engine

import app.ladder.Account
import app.ladder.Action
import app.ladder.Bar
import app.ladder.Rules
import app.ladder.SimSetup
import app.ladder.SizeMode
import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class NextStepTest {
  private val rules = Rules(dropPct = 0.10, risePct = 0.20, addFrac = 0.50, cutFrac = 0.20, sizeMode = SizeMode.POS)
  private val account = Account(shares = 100.0, cash = 10_000.0, refPrice = 100.0)
  private val sim = SimSetup(startDate = "2024-01-01")

  private fun flat(lastClose: Double, rawScale: Double = 1.0): List<Bar> {
    val day0 = LocalDate.parse("2024-01-01")
    val flatDays = (0 until 25).map { Bar(day0.plusDays(it.toLong()).toString(), 100.0 / rawScale, 100.0 / rawScale, 100.0) }
    return flatDays + Bar(day0.plusDays(25).toString(), lastClose / rawScale, lastClose / rawScale, lastClose)
  }

  @Test fun reachedAddPriceGivesDueBuy() {
    val s = Engine.nextStep(flat(89.0), rules, sim, account)
    assertEquals(90.0, s.addPrice, 1e-9)
    assertEquals(120.0, s.cutPrice, 1e-9)
    assertEquals(5_000.0, s.addAmount, 1e-9)
    assertEquals(56L, s.addShares)
    assertNotNull(s.due)
    val due = s.due!!
    assertEquals(Action.ADD, due.action)
    assertEquals(5_000.0, due.amount, 1e-9)
    assertEquals(56L, Math.round(due.sharesDelta))
    val e = 100 * 89.0 + 10_000.0
    assertEquals(100 * 89.0 / e, s.weightNow, 1e-12)
    assertEquals(s.weightNow, due.weightBefore, 1e-12)
    val sh2 = 100 + 5_000 * (1 - rules.feeBuy) / 89.0
    assertEquals(sh2 * 89.0 / (sh2 * 89.0 + 5_000.0), due.weightAfter, 1e-12)
    val shAtAdd = 100 + 5_000 * (1 - rules.feeBuy) / 90.0
    assertEquals(shAtAdd * 90.0 / (shAtAdd * 90.0 + 5_000.0), s.weightAfterAdd, 1e-12)
  }

  @Test fun dueDayAlsoGivesTheLevelsAfterTheFill() {
    val s = Engine.nextStep(flat(89.0), rules, sim, account)
    val a = s.afterDue!!
    assertEquals(89.0, a.refPrice, 1e-9)
    assertEquals(80.10, a.addPrice, 1e-9)
    assertEquals(106.80, a.cutPrice, 1e-9)
    assertEquals(s.due!!.weightAfter, a.weightNow, 1e-12)
    assertNull(a.due)
    assertNull(a.afterDue)
  }

  @Test fun notYetAtPriceHasNoDue() {
    val s = Engine.nextStep(flat(95.0), rules, sim, account)
    assertNull(s.afterDue)
    assertNull(s.due)
    assertEquals(90.0, s.addPrice, 1e-9)
  }

  @Test fun cutDueSellsShareOfPosition() {
    val s = Engine.nextStep(flat(125.0), rules, sim, account)
    assertNotNull(s.due)
    val due = s.due!!
    assertEquals(Action.CUT, due.action)
    assertEquals(-0.20 * 100 * 125.0, due.amount, 1e-9)
    assertEquals(-20.0, due.sharesDelta, 1e-9)
    assertEquals(0.20 * 100 * 120.0, s.cutAmount, 1e-9)
    assertEquals(20L, s.cutShares)
  }

  @Test fun pricesAreConvertedToRealScaleFromAdj() {
    val s = Engine.nextStep(flat(89.0, rawScale = 2.0), rules, sim, account)
    assertEquals(89.0, s.close, 1e-9)
    assertEquals(90.0, s.addPrice, 1e-9)
    assertNotNull(s.due)
  }

  @Test fun unsetAccountBecomesTodayEntryAtStrategyWeight() {
    val bars = flat(100.0)
    val r = Engine.simulate(bars, LocalDate.parse("2024-01-01"), rules, sim)
    val s = Engine.nextStep(bars, rules, sim, Account())
    val e = s.entry!!
    assertEquals(r.refPrice, s.refPrice, 1e-9)
    assertEquals(sim.capital - e.fee, s.equity, 1e-6)
    assertEquals(0.4994, e.targetWeight, 5e-5)
    assertEquals(249L, e.shares)
    assertFalse(s.guard.active)
  }

  @Test fun performanceOfBuyAndHoldMatchesHandCalc() {
    val bars = listOf(Bar("2024-01-01", 100.0, 100.0), Bar("2024-01-02", 100.0, 200.0), Bar("2024-01-03", 100.0, 100.0))
    val p = Engine.performance(doubleArrayOf(100.0, 200.0, 100.0), bars, 100.0, 0.0)
    assertEquals(-0.5, p.maxDrawdown, 1e-12)
    assertEquals(-0.5, p.holdMaxDrawdown, 1e-12)
    assertEquals(2 / 365.25, p.years, 1e-12)
    assertEquals(0.0, p.holdCagr, 1e-12)
  }

  @Test fun entryOnDueDayTargetsWeightAfterTheFillAndUsesTodayAsReference() {
    val bars = flat(89.0)
    val s = Engine.nextStep(bars, rules, sim, Account())
    val e = s.entry!!
    val r = Engine.simulate(bars, LocalDate.parse("2024-01-01"), rules, sim)
    val strategy = Engine.nextStep(bars, rules, sim, Account(r.shares, r.cash, 0.0, ""), r)
    assertNotNull(strategy.due)
    assertEquals(strategy.afterDue!!.weightNow, e.targetWeight, 1e-12)
    assertEquals(89.0, s.refPrice, 1e-9)
    assertEquals(80.10, s.addPrice, 1e-9)
    assertNull(s.due)
    assertNull(s.afterDue)
  }

  @Test fun myAccountDueDayStillShowsTheDueUnderStrategyReference() {
    val s = Engine.nextStep(flat(89.0), rules, sim, Account(100.0, 10_000.0, 500.0, ""))
    assertNotNull(s.due)
    assertEquals(90.0, s.addPrice, 1e-9)
  }

  @Test fun myFillPriceModeUsesMyReferenceOnDueDay() {
    val s = Engine.nextStep(flat(89.0), rules.copy(refMode = app.ladder.RefMode.MY_FILL_PRICE), sim, Account(100.0, 10_000.0, 500.0, ""))
    assertNotNull(s.due)
    assertEquals(450.0, s.addPrice, 1e-9)
  }
}
