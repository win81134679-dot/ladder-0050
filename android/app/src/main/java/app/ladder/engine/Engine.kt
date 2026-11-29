package app.ladder.engine

import app.ladder.Account
import app.ladder.Action
import app.ladder.Bar
import app.ladder.ContribPolicy
import app.ladder.Fill
import app.ladder.Guard
import app.ladder.GuardStatus
import app.ladder.EntryPlan
import app.ladder.NextStep
import app.ladder.Performance
import app.ladder.RefMode
import app.ladder.Rules
import app.ladder.SimResult
import app.ladder.SimSetup
import app.ladder.SizeMode
import java.time.LocalDate
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.round

/** 規則正本是 Python `guard_lab.reference()`；這裡逐行對應，改規則先改 Python 再重產 docs/vectors。 */
object Engine {
  private const val TRADING_DAYS = 252.0

  private class Exec(val shares: Double, val cash: Double, val dShares: Double)

  private fun execute(sh: Double, cash: Double, pend: Double, p: Double, rules: Rules): Exec = when {
    pend > 0 -> {
      val b = min(pend, cash)
      val got = b * (1 - rules.feeBuy) / p
      Exec(sh + got, cash - b, got)
    }
    pend < 0 -> {
      val ss = min(sh, -pend / p)
      Exec(sh - ss, cash + ss * p * (1 - rules.feeSell), -ss)
    }
    else -> Exec(sh, cash, 0.0)
  }

  private fun weight(sh: Double, cash: Double, p: Double): Double {
    val v = sh * p
    return if (v + cash > 0) v / (v + cash) else 0.0
  }

  /** 保護是否生效只看行情，跟帳戶無關；crash 的 60 天窗從 [from] 才開始累計（跟 Python 從起點起算一致）。 */
  internal fun guardSeries(m: Market, guard: Guard, from: Int): BooleanArray {
    val n = m.close.size
    val out = BooleanArray(n)
    var until = -1
    for (t in from until n) {
      if (m.crash[t] && (guard == Guard.FAST_STOP || guard == Guard.FAST_DERISK)) until = t + 60
      val wkBelow = !m.weeklyMa52[t].isNaN() && m.close[t] < m.weeklyMa52[t]
      out[t] = when (guard) {
        Guard.NONE -> false
        Guard.BEAR_STOP, Guard.BEAR_DERISK -> m.bear[t]
        Guard.FAST_STOP, Guard.FAST_DERISK -> until >= t
        Guard.WEEKLY_DERISK, Guard.WEEKLY_STOP -> wkBelow
      }
    }
    return out
  }

  /** 每個月 [dayOfMonth] 號起的第一個交易日；那個月之後都沒有交易日就用該月最後一個交易日。 */
  internal fun depositDays(dates: List<LocalDate>, dayOfMonth: Int): BooleanArray {
    val out = BooleanArray(dates.size)
    var i = 0
    while (i < dates.size) {
      var j = i
      while (j < dates.size && dates[j].year == dates[i].year && dates[j].monthValue == dates[i].monthValue) j++
      val hit = (i until j).firstOrNull { dates[it].dayOfMonth >= dayOfMonth } ?: (j - 1)
      out[hit] = true
      i = j
    }
    return out
  }

  private fun cashRate(rules: Rules) = (1 + rules.cashRateYear).pow(1 / TRADING_DAYS) - 1

  fun simulate(bars: List<Bar>, start: LocalDate, rules: Rules, sim: SimSetup): SimResult {
    val m = Indicators.market(bars)
    val s = m.dates.indexOfFirst { !it.isBefore(start) }
    require(s >= 0) { "起始日 $start 之後沒有行情" }
    val n = bars.size
    val o = m.open
    val c = m.close
    val e0 = sim.capital
    val w0 = sim.initialWeight
    val rate = cashRate(rules)
    val gnowSeries = guardSeries(m, rules.guard, s)

    var cash = e0
    var sh = 0.0
    var pend = 0.0
    var ref = 0.0
    var refEntering = 0.0
    var gact = false
    var hasPend = false
    var pendIdx = -1
    var cpend = 0.0
    var cpendIdx = -1
    val contrib = sim.contribution
    val contribFrom = contrib.startDate.takeIf { it.isNotEmpty() }?.let(LocalDate::parse)
    val deposits = depositDays(m.dates, contrib.dayOfMonth)
    val fills = ArrayList<Fill>()
    val equity = DoubleArray(n - s)
    val weights = DoubleArray(n - s)

    for (t in s until n) {
      if (t == s) {
        val amt = w0 * e0
        sh = amt * (1 - rules.feeBuy) / o[t]
        cash -= amt
        ref = o[t]
      } else {
        if (hasPend) {
          val before = weight(sh, cash, o[t])
          val ex = execute(sh, cash, pend, o[t], rules)
          fills[pendIdx] = fills[pendIdx].copy(
            sharesDelta = ex.dShares,
            weightBefore = before,
            weightAfter = weight(ex.shares, ex.cash, o[t]),
            fillDate = m.dates[t].toString(),
            fillPrice = o[t],
          )
          sh = ex.shares
          cash = ex.cash
        }
        // 入金買進排在加減碼之後成交，兩筆各自受現金上限限制（跟 contrib_lab.reference_contrib 一致）。
        if (cpend > 0) {
          val before = weight(sh, cash, o[t])
          val ex = execute(sh, cash, cpend, o[t], rules)
          fills[cpendIdx] = fills[cpendIdx].copy(
            sharesDelta = ex.dShares,
            weightBefore = before,
            weightAfter = weight(ex.shares, ex.cash, o[t]),
            fillDate = m.dates[t].toString(),
            fillPrice = o[t],
          )
          sh = ex.shares
          cash = ex.cash
        }
      }
      pend = 0.0
      cpend = 0.0
      hasPend = false
      cash *= 1 + rate
      val e = sh * c[t] + cash

      val gnow = gnowSeries[t]
      val derisk = rules.guard.derisk
      val on = gnow && !gact && derisk
      val off = !gnow && gact && derisk
      gact = gnow
      if (t == n - 1) refEntering = ref
      val dn = !gnow && c[t] <= ref * (1 - rules.dropPct)
      val up = !dn && c[t] >= ref * (1 + rules.risePct)
      var action: Action? = null
      if (dn) {
        pend = when (rules.sizeMode) {
          SizeMode.CAP -> rules.addFrac * e0
          SizeMode.EQ -> rules.addFrac * e
          SizeMode.POS -> rules.addFrac * cash
        }
        ref = c[t]
        action = Action.ADD
      } else if (up) {
        pend = -when (rules.sizeMode) {
          SizeMode.CAP -> rules.cutFrac * e0
          SizeMode.EQ -> rules.cutFrac * e
          SizeMode.POS -> rules.cutFrac * sh * c[t]
        }
        ref = c[t]
        action = Action.CUT
      }
      if (on) {
        pend = min(0.0, rules.floorWeight * e - sh * c[t])
        ref = c[t]
        action = Action.DERISK
      } else if (off) {
        pend = maxOf(0.0, w0 * e - sh * c[t])
        ref = c[t]
        action = Action.RESTORE
      }
      if (action != null) {
        val ex = execute(sh, cash, pend, c[t], rules)
        fills.add(
          Fill(
            date = m.dates[t].toString(),
            action = action,
            signalClose = c[t],
            amount = pend,
            sharesDelta = ex.dShares,
            weightBefore = weight(sh, cash, c[t]),
            weightAfter = weight(ex.shares, ex.cash, c[t]),
            fillDate = "",
            fillPrice = 0.0,
          ),
        )
        hasPend = true
        pendIdx = fills.lastIndex
      }
      var eq = e
      val depositToday = contrib.amount > 0 && deposits[t] && t > s && t < n - 1 &&
        (contribFrom == null || !m.dates[t].isBefore(contribFrom))
      if (depositToday) {
        val w = if (e > 0) sh * c[t] / e else w0
        cash += contrib.amount
        eq += contrib.amount
        val date = m.dates[t].toString()
        fills.add(Fill(date, Action.DEPOSIT, c[t], contrib.amount, 0.0, w, sh * c[t] / eq, date, 0.0))
        val buy = when (contrib.policy) {
          ContribPolicy.ALL_CASH -> 0.0
          ContribPolicy.SPLIT_INITIAL -> contrib.amount * w0
          ContribPolicy.KEEP_WEIGHT -> contrib.amount * w
          ContribPolicy.GUARD_AWARE -> if (gnow) 0.0 else contrib.amount * w
        }
        if (buy > 0) {
          cpend = buy
          val ex = execute(sh, cash, buy, c[t], rules)
          fills.add(Fill(date, Action.CONTRIB_BUY, c[t], buy, ex.dShares, weight(sh, cash, c[t]), weight(ex.shares, ex.cash, c[t]), "", 0.0))
          cpendIdx = fills.lastIndex
        }
      }
      equity[t - s] = eq
      weights[t - s] = if (eq > 0) sh * c[t] / eq else 0.0
    }
    return SimResult(fills, equity, weights, sh, cash, ref, refEntering)
  }

  /**
   * 首頁要的下一步。價位全部換成今天的真實價（[Bar.scaleTo]）。
   * 時機看策略、金額看帳戶（docs/畫面.md〈訊號從 2008 起算，資金從今天起算〉）：
   * - 帳戶有填：股數、預備金用真實的；參考價在 [RefMode.SIGNAL_CLOSE] 用策略的（[SimResult.refEntering]），[RefMode.MY_FILL_PRICE] 用帳戶的。
   * - 帳戶沒填：照 [SimSetup.capital] 試算今天進場（[EntryPlan]），加碼／減碼卡用進場之後的帳戶算。
   * [simResult] 沒給就現跑。保護的「剛觸發／剛結束」用前一天的狀態判斷，因為真實帳戶沒有模擬的 gact 可看。
   */
  fun nextStep(bars: List<Bar>, rules: Rules, sim: SimSetup, account: Account, simResult: SimResult? = null): NextStep {
    val m = Indicators.market(bars)
    val lastBar = bars.last()
    val k = lastBar.scaleTo(lastBar)
    val closeReal = lastBar.rawClose
    val needSim = !account.isSet || rules.refMode == RefMode.SIGNAL_CLOSE
    val r = if (needSim) simResult ?: simulate(bars, LocalDate.parse(sim.startDate), rules, sim) else null

    if (account.isSet) {
      val ref = when {
        rules.refMode == RefMode.SIGNAL_CLOSE -> r!!.refEntering * k
        account.refPrice > 0 -> account.refPrice
        else -> closeReal
      }
      return step(bars, m, rules, sim, account.shares, account.cash, ref)
    }

    val strategy = step(bars, m, rules, sim, r!!.shares / k, r.cash, r.refEntering * k)
    val target = strategy.afterDue?.weightNow ?: strategy.weightNow
    val plan = entryPlan(sim.capital, target, closeReal, rules)
    val ref = if (strategy.due != null) closeReal else r.refEntering * k
    return step(bars, m, rules, sim, plan.shares.toDouble(), plan.cashLeft, ref).copy(due = null, afterDue = null, entry = plan)
  }

  /** 在 [invest] × [targetWeight] 之內、含預估手續費（跟記成交表單同一套 [Ledger.estFee]）買得起的最多整股數，以 [price] 估。 */
  fun entryPlan(invest: Double, targetWeight: Double, price: Double, rules: Rules): EntryPlan {
    val budget = invest * targetWeight
    fun fits(n: Long): Boolean = n == 0L || n * price + Ledger.estFee(n * price, rules) <= budget
    var n = maxOf(0L, floor(budget / (price * (1 + rules.feeBuy * rules.feeDiscount))).toLong())
    while (n > 0 && !fits(n)) n--
    while (fits(n + 1)) n++
    val cost = n * price
    val fee = if (n > 0) Ledger.estFee(cost, rules) else 0.0
    val cashLeft = invest - cost - fee
    val held = cost + cashLeft
    return EntryPlan(invest, price, n, cost, fee, cashLeft, if (held > 0) cost / held else 0.0, targetWeight)
  }

  private fun step(bars: List<Bar>, m: Market, rules: Rules, sim: SimSetup, sh: Double, cash: Double, ref: Double): NextStep {
    val last = bars.lastIndex
    val lastBar = bars[last]
    val k = lastBar.scaleTo(lastBar)
    val closeReal = lastBar.rawClose
    val s0 = m.dates.indexOfFirst { !it.isBefore(LocalDate.parse(sim.startDate)) }.coerceAtLeast(0)

    val e = sh * closeReal + cash
    val weightNow = if (e > 0) sh * closeReal / e else 0.0
    val g = guardSeries(m, rules.guard, s0)
    val gnow = g[last]
    val gPrev = last > s0 && g[last - 1]

    // 顯示的價位對齊成交檔位：收盤價一定在檔位上，所以「收盤 ≤ 門檻」等於「收盤 ≤ 往下取的那一檔」，規則不變。
    val addPrice = Tick.floor(ref * (1 - rules.dropPct))
    val addAmount = min(buyAmount(rules, sim, sh, cash, addPrice), cash)
    val addShares = round(addAmount / addPrice).toLong()
    val afterAdd = execute(sh, cash, addAmount, addPrice, rules)
    val cutPrice = Tick.ceil(ref * (1 + rules.risePct))
    val cutAmount = min(sellAmount(rules, sim, sh, cash, cutPrice), sh * cutPrice)
    val cutShares = round(cutAmount / cutPrice).toLong()
    val afterCut = execute(sh, cash, -cutAmount, cutPrice, rules)

    val dn = !gnow && closeReal <= ref * (1 - rules.dropPct)
    val up = !dn && closeReal >= ref * (1 + rules.risePct)
    val on = gnow && !gPrev && rules.guard.derisk
    val off = !gnow && gPrev && rules.guard.derisk
    var action: Action? = null
    var pend = 0.0
    if (dn) {
      action = Action.ADD
      pend = min(buyAmount(rules, sim, sh, cash, closeReal), cash)
    } else if (up) {
      action = Action.CUT
      pend = -min(sellAmount(rules, sim, sh, cash, closeReal), sh * closeReal)
    }
    if (on) {
      action = Action.DERISK
      pend = min(0.0, rules.floorWeight * e - sh * closeReal)
    } else if (off) {
      action = Action.RESTORE
      pend = maxOf(0.0, sim.initialWeight * e - sh * closeReal)
    }
    var after: Account? = null
    val due = if (action != null && abs(pend) > 0) {
      val ex = execute(sh, cash, pend, closeReal, rules)
      after = Account(ex.shares, ex.cash, closeReal, lastBar.date)
      Fill(
        date = lastBar.date,
        action = action,
        signalClose = closeReal,
        amount = pend,
        sharesDelta = ex.dShares,
        weightBefore = weightNow,
        weightAfter = weight(ex.shares, ex.cash, closeReal),
        fillDate = "",
        fillPrice = 0.0,
      )
    } else {
      null
    }

    return NextStep(
      asOf = lastBar.date,
      close = closeReal,
      refPrice = ref,
      weightNow = weightNow,
      equity = e,
      addPrice = addPrice,
      addShares = addShares,
      addAmount = addAmount,
      weightAfterAdd = weight(afterAdd.shares, afterAdd.cash, addPrice),
      cutPrice = cutPrice,
      cutShares = cutShares,
      cutAmount = cutAmount,
      weightAfterCut = weight(afterCut.shares, afterCut.cash, cutPrice),
      guard = guardStatus(m, rules.guard, gnow, k),
      due = due,
      afterDue = after?.let { step(bars, m, rules, sim, it.shares, it.cash, closeReal).copy(due = null, afterDue = null) },
    )
  }

  /** cap 模式用模擬的起始資金當基準：真實帳戶沒有「起始資金」，跟 TradingView 版的 initial_capital 同一個輸入。 */
  private fun buyAmount(rules: Rules, sim: SimSetup, sh: Double, cash: Double, price: Double): Double = when (rules.sizeMode) {
    SizeMode.CAP -> rules.addFrac * sim.capital
    SizeMode.EQ -> rules.addFrac * (sh * price + cash)
    SizeMode.POS -> rules.addFrac * cash
  }

  private fun sellAmount(rules: Rules, sim: SimSetup, sh: Double, cash: Double, price: Double): Double = when (rules.sizeMode) {
    SizeMode.CAP -> rules.cutFrac * sim.capital
    SizeMode.EQ -> rules.cutFrac * (sh * price + cash)
    SizeMode.POS -> rules.cutFrac * sh * price
  }

  private fun guardStatus(m: Market, guard: Guard, gnow: Boolean, k: Double): GuardStatus {
    val last = m.close.lastIndex
    val s200 = m.sma200[last]
    val rising = if (last >= 20 && !s200.isNaN() && !m.sma200[last - 20].isNaN()) s200 > m.sma200[last - 20] else null
    val (name, trigger) = when (guard) {
      Guard.NONE -> "沒有啟用保護" to ""
      Guard.BEAR_STOP -> "空頭停止加碼" to "收盤在 SMA200 下且 SMA200 下彎"
      Guard.BEAR_DERISK -> "空頭降持股" to "收盤在 SMA200 下且 SMA200 下彎"
      Guard.FAST_STOP -> "急殺停止加碼" to "20 日內跌 15% 後 60 天內"
      Guard.FAST_DERISK -> "急殺降持股" to "20 日內跌 15% 後 60 天內"
      Guard.WEEKLY_DERISK -> "跌破週 SMA52 降持股" to "收盤在週 SMA52 下"
      Guard.WEEKLY_STOP -> "跌破週 SMA52 停止加碼" to "收盤在週 SMA52 下"
    }
    val detail = when {
      guard == Guard.NONE -> name
      gnow -> "$name：已觸發（$trigger）"
      else -> "$name：沒有觸發"
    }
    return GuardStatus(active = gnow, sma200 = s200.takeUnless { it.isNaN() }?.times(k), sma200Rising = rising, detail = detail)
  }

  /**
   * 年化用 252 個交易日；[capital] 是起始資金，[equity]／[bars] 從起始日起、等長。
   * 一直抱著＝起始日開盤全買、扣買進手續費。最大回撤是負數（−0.33＝回撤 33%），起始資金算進峰值。
   */
  fun performance(equity: DoubleArray, bars: List<Bar>, capital: Double, feeBuy: Double): Performance {
    require(equity.size == bars.size && equity.isNotEmpty()) { "equity 與 bars 要等長且不為空" }
    // 用日曆年：台股一年約 245 個交易日，用 252 會把年數算少、年化算高（TradingView 也用日曆時間）。
    val days = java.time.temporal.ChronoUnit.DAYS.between(LocalDate.parse(bars.first().date), LocalDate.parse(bars.last().date))
    val years = maxOf(days, 1L) / 365.25
    val units = capital * (1 - feeBuy) / bars[0].open
    val hold = DoubleArray(bars.size) { units * bars[it].close }
    return Performance(
      cagr = (equity.last() / capital).pow(1 / years) - 1,
      maxDrawdown = maxDrawdown(equity, capital),
      holdCagr = (hold.last() / capital).pow(1 / years) - 1,
      holdMaxDrawdown = maxDrawdown(hold, capital),
      years = years,
    )
  }

  private fun maxDrawdown(series: DoubleArray, initial: Double): Double {
    var peak = initial
    var worst = 0.0
    for (v in series) {
      if (v > peak) peak = v
      worst = min(worst, v / peak - 1)
    }
    return worst
  }
}
