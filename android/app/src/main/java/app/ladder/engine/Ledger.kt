package app.ladder.engine

import app.ladder.Bar
import app.ladder.CashMove
import app.ladder.Opening
import app.ladder.Position
import app.ladder.RefMode
import app.ladder.Rules
import app.ladder.Side
import app.ladder.Trade
import app.ladder.TradeKind
import kotlin.math.floor
import kotlin.math.max

class LedgerException(message: String) : IllegalArgumentException(message)

/** 期初＋成交簿＋入金出金 → 持倉。規則正本是 tools/gen_ledger_vectors.py 的 position()。 */
object Ledger {
  private val refKinds = setOf(TradeKind.ADD, TradeKind.CUT, TradeKind.DERISK, TradeKind.RESTORE)

  fun estFee(gross: Double, rules: Rules): Double = max(rules.minFee, floor(gross * rules.feeBuy * rules.feeDiscount))

  fun estTax(gross: Double, rules: Rules): Double = floor(gross * (rules.feeSell - rules.feeBuy))

  /** 賣超過持股丟 [LedgerException]；畫面存檔前用候選清單呼叫一次就能擋下。 */
  fun position(opening: Opening, trades: List<Trade>, moves: List<CashMove>, rules: Rules, bars: List<Bar>): Position {
    var shares = opening.shares
    var cost = opening.shares * opening.avgCost
    var cash = opening.cash
    var realized = 0.0
    var fees = 0.0
    var deposits = 0.0
    var ref = opening.refPrice
    var refDate = opening.date
    if (ref <= 0) ref = (if (opening.date.isNotEmpty()) closeOnOrBefore(bars, opening.date) else null) ?: opening.avgCost

    val events = moves.mapIndexed { i, m -> Event(m.date, 0, i, move = m) } + trades.mapIndexed { i, t -> Event(t.date, 1, i, trade = t) }
    for (e in events.sortedWith(compareBy<Event>({ it.date }, { it.order }, { it.index }))) {
      val m = e.move
      if (m != null) {
        cash += m.amount
        deposits += m.amount
        continue
      }
      val t = e.trade!!
      val gross = t.shares * t.price
      val fee = t.fee ?: estFee(gross, rules)
      when (t.side) {
        Side.BUY -> {
          cash -= gross + fee
          cost += gross + fee
          shares += t.shares
          fees += fee
        }
        Side.SELL -> {
          if (t.shares > shares + 1e-9) throw LedgerException("${t.date} 賣 ${fmt(t.shares)} 股，但只有 ${fmt(shares)} 股")
          val tax = t.tax ?: estTax(gross, rules)
          val out = cost / shares * t.shares
          cash += gross - fee - tax
          realized += gross - fee - tax - out
          cost -= out
          shares -= t.shares
          fees += fee + tax
          if (shares <= 1e-9) {
            shares = 0.0
            cost = 0.0
          }
        }
      }
      if (t.kind in refKinds || ref <= 0) {
        ref = when {
          rules.refMode == RefMode.MY_FILL_PRICE || t.kind !in refKinds -> t.price
          t.signalClose > 0 -> t.signalClose
          else -> closeBefore(bars, t.date) ?: t.price
        }
        refDate = t.signalDate.ifEmpty { t.date }
      }
    }
    return Position(
      shares = shares,
      avgCost = if (shares > 0) cost / shares else 0.0,
      costBasis = cost,
      cash = cash,
      realizedPnl = realized,
      feesPaid = fees,
      netDeposits = deposits,
      refPrice = ref,
      refDate = refDate,
    )
  }

  /** 加碼／減碼這種有訊號的成交，訊號日是成交日前一個交易日；畫面預填用。 */
  fun signalFor(bars: List<Bar>, fillDate: String): Pair<String, Double>? =
    bars.lastOrNull { it.date < fillDate }?.let { it.date to it.rawClose }

  private class Event(val date: String, val order: Int, val index: Int, val move: CashMove? = null, val trade: Trade? = null)

  private fun closeOnOrBefore(bars: List<Bar>, date: String): Double? = bars.lastOrNull { it.date <= date }?.rawClose

  private fun closeBefore(bars: List<Bar>, date: String): Double? = bars.lastOrNull { it.date < date }?.rawClose

  private fun fmt(x: Double): String = if (x == floor(x)) x.toLong().toString() else x.toString()
}
