package app.ladder.ui

import app.ladder.Action
import app.ladder.Bar
import app.ladder.CashMove
import app.ladder.Opening
import app.ladder.Performance
import app.ladder.Rules
import app.ladder.Side
import app.ladder.SimSetup
import app.ladder.Trade
import app.ladder.engine.Engine
import app.ladder.engine.Indicators
import app.ladder.engine.Ledger
import java.time.LocalDate
import java.util.Locale
import kotlin.math.abs

/** 歷史頁一條走勢：每天一筆，[price] 是真實收盤；[perf] 是扣掉入出金的時間加權績效，帳戶曾經 ≤ 0 時是 null。 */
class HistorySeries(val dates: List<String>, val weight: DoubleArray, val price: DoubleArray, val guard: BooleanArray, val perf: Performance?)

/** 成交清單的一列；價位、股數都已換成真實價位。[fillDate] 空白＝明天開盤才成交。 */
data class HistoryRow(
  val date: String,
  val label: String,
  val buy: Boolean,
  val signalClose: Double,
  val fillDate: String,
  val fillPrice: Double,
  val shares: Double,
  val weightBefore: Double,
  val weightAfter: Double,
  val amount: Double,
  val shareOfEquity: Double,
)

class History(val series: HistorySeries, val rows: List<HistoryRow>)

/**
 * 入出金會讓總資產跳一階，直接拿總資產算年化會把新錢算成報酬。這裡用時間加權：每天的報酬＝(今天總資產−今天入金)／昨天總資產，
 * 串成一條從起始資金出發的指數，再交給 [Engine.performance]（它的「一直抱著」也是從同一筆起始資金出發）。
 */
internal fun twrIndex(equity: DoubleArray, flows: DoubleArray): DoubleArray? {
  if (equity.isEmpty() || equity.any { it <= 0 }) return null
  val out = DoubleArray(equity.size)
  out[0] = equity[0]
  for (t in 1 until equity.size) out[t] = out[t - 1] * (equity[t] - flows[t]) / equity[t - 1]
  return out
}

private fun guardSlice(bars: List<Bar>, rules: Rules, s: Int): BooleanArray {
  val g = Engine.guardSeries(Indicators.market(bars), rules.guard, s)
  return g.copyOfRange(s, bars.size)
}

fun simHistory(bars: List<Bar>, rules: Rules, sim: SimSetup): History {
  val start = LocalDate.parse(sim.startDate)
  val r = Engine.simulate(bars, start, rules, sim)
  val s = bars.indexOfFirst { !LocalDate.parse(it.date).isBefore(start) }
  val sub = bars.subList(s, bars.size)
  val index = sub.indices.associateBy { sub[it].date }
  val flows = DoubleArray(sub.size)
  for (f in r.fills) if (f.action == Action.DEPOSIT) index[f.date]?.let { flows[it] += f.amount }
  val perf = twrIndex(r.equity, flows)?.let { Engine.performance(it, sub, sim.capital, rules.feeBuy) }
  val rows = r.fills.filter { it.action != Action.DEPOSIT && it.action != Action.WITHDRAW }.map { f ->
    val t = index.getValue(f.date)
    val bar = sub[t]
    val kSig = bar.rawClose / bar.close
    val fillBar = index[f.fillDate]?.let { sub[it] }
    val fillReal = fillBar?.let { f.fillPrice * it.rawClose / it.close } ?: 0.0
    val shares = if (fillBar != null && fillReal > 0) f.sharesDelta * f.fillPrice / fillReal else f.sharesDelta / kSig
    HistoryRow(
      date = f.date,
      label = Texts.action(f.action),
      buy = f.amount > 0,
      signalClose = f.signalClose * kSig,
      fillDate = f.fillDate,
      fillPrice = fillReal,
      shares = shares,
      weightBefore = f.weightBefore,
      weightAfter = f.weightAfter,
      amount = abs(f.amount),
      shareOfEquity = abs(f.amount) / r.equity[t],
    )
  }
  return History(HistorySeries(sub.map { it.date }, r.weight, DoubleArray(sub.size) { sub[it].rawClose }, guardSlice(bars, rules, s), perf), rows)
}

/** 從期初（或第一筆成交、入出金）那天起，每天用 Ledger 推當天的持倉。帳戶全空時回 null。成交簿有誤丟 LedgerException。 */
fun myHistory(bars: List<Bar>, rules: Rules, opening: Opening, trades: List<Trade>, moves: List<CashMove>): History? {
  val starts = buildList {
    if (opening.date.isNotEmpty() && (opening.shares > 0 || opening.cash > 0)) add(opening.date)
    trades.minOfOrNull { it.date }?.let(::add)
    moves.minOfOrNull { it.date }?.let(::add)
  }
  val start = starts.minOrNull() ?: return null
  val s = bars.indexOfFirst { it.date >= start }
  if (s < 0) return null
  val sub = bars.subList(s, bars.size)
  val equity = DoubleArray(sub.size)
  val weight = DoubleArray(sub.size)
  val flows = DoubleArray(sub.size)
  for ((i, b) in sub.withIndex()) {
    val p = Ledger.position(opening, trades.filter { it.date <= b.date }, moves.filter { it.date <= b.date }, rules, bars)
    val v = p.shares * b.rawClose
    equity[i] = v + p.cash
    weight[i] = if (equity[i] > 0) v / equity[i] else 0.0
    // 期初那天的入金已經在 equity[0] 裡，不算當天的流入。
    if (i > 0) flows[i] = moves.filter { it.date > sub[i - 1].date && it.date <= b.date }.sumOf { it.amount }
  }
  val perf = twrIndex(equity, flows)?.let { Engine.performance(it, sub, it[0], rules.feeBuy) }
  val ordered = trades.withIndex().sortedWith(compareBy({ it.value.date }, { it.index })).map { it.value }
  val rows = ordered.mapIndexed { i, t ->
    val ms = moves.filter { it.date <= t.date }
    val before = Ledger.position(opening, ordered.take(i), ms, rules, bars)
    val after = Ledger.position(opening, ordered.take(i + 1), ms, rules, bars)
    val gross = t.shares * t.price
    val eBefore = before.shares * t.price + before.cash
    HistoryRow(
      date = t.date,
      label = Texts.kind(t.kind),
      buy = t.side == Side.BUY,
      signalClose = t.signalClose,
      fillDate = t.date,
      fillPrice = t.price,
      shares = t.shares,
      weightBefore = weightOf(before, t.price),
      weightAfter = weightOf(after, t.price),
      amount = gross,
      shareOfEquity = if (eBefore > 0) gross / eBefore else 0.0,
    )
  }
  return History(HistorySeries(sub.map { it.date }, weight, DoubleArray(sub.size) { sub[it].rawClose }, guardSlice(bars, rules, s), perf), rows)
}

private fun csvNum(v: Double, d: Int) = String.format(Locale.US, "%.${d}f", v)

fun historyCsv(rows: List<HistoryRow>): String = buildString {
  append("訊號日,動作,買賣,訊號收盤,成交日,成交價,股數,持股前,持股後,金額,占總資產\n")
  for (r in rows) {
    append(r.date).append(',').append(r.label).append(',').append(if (r.buy) "買" else "賣").append(',')
    append(if (r.signalClose > 0) csvNum(r.signalClose, 2) else "").append(',')
    append(r.fillDate).append(',').append(if (r.fillPrice > 0) csvNum(r.fillPrice, 2) else "").append(',')
    append(csvNum(abs(r.shares), 2)).append(',')
    append(csvNum(r.weightBefore, 4)).append(',').append(csvNum(r.weightAfter, 4)).append(',')
    append(csvNum(r.amount, 0)).append(',').append(csvNum(r.shareOfEquity, 4)).append('\n')
  }
}
