package app.ladder.work

import app.ladder.AppSettings
import app.ladder.Bar
import app.ladder.NextStep
import app.ladder.quote.IntradayQuote
import app.ladder.quote.Quote
import app.ladder.quote.QuoteKind
import java.time.Instant

sealed interface PreCloseOutcome {
  data class Sent(val side: PreCloseSide, val quote: Quote) : PreCloseOutcome
  data object NotCrossed : PreCloseOutcome
  data class Skipped(val reason: Reason) : PreCloseOutcome

  enum class Reason { DISABLED, NO_MARKET_DATA, OUT_OF_HOURS, NOT_TRADING_DAY, NO_PRICE, QUOTE_FAILED }
}

/**
 * 尾盤預警：用快取的日 K（昨天收盤算出的加碼／減碼價）＋盤中現價。已經 ≤ 加碼價（保護中不算）或 ≥ 減碼價才通知。
 * 報價日不是今天＝今天沒開盤（國定假日），不通知。只有昨收可用時也不通知：那不是盤中的價。
 */
class PreCloseCheck(
  private val settings: () -> AppSettings,
  private val bars: () -> List<Bar>?,
  private val plan: (List<Bar>) -> NextStep,
  private val quote: () -> Quote?,
  private val sink: NotificationSink,
  private val clock: () -> Instant = Instant::now,
) {
  /** [slot] 0 是第一次（13:15），之後的是再提醒。 */
  fun run(slot: Int): PreCloseOutcome {
    if (!settings().notifyPreClose) return PreCloseOutcome.Skipped(PreCloseOutcome.Reason.DISABLED)
    val b = bars()?.takeIf { it.isNotEmpty() } ?: return PreCloseOutcome.Skipped(PreCloseOutcome.Reason.NO_MARKET_DATA)
    val q = try {
      quote()
    } catch (e: Exception) {
      return PreCloseOutcome.Skipped(PreCloseOutcome.Reason.QUOTE_FAILED)
    } ?: return PreCloseOutcome.Skipped(PreCloseOutcome.Reason.OUT_OF_HOURS)
    val today = clock().atZone(IntradayQuote.TAIPEI).toLocalDate()
    if (q.date != today) return PreCloseOutcome.Skipped(PreCloseOutcome.Reason.NOT_TRADING_DAY)
    if (q.kind == QuoteKind.PREVIOUS_CLOSE) return PreCloseOutcome.Skipped(PreCloseOutcome.Reason.NO_PRICE)
    // 昨天到價、今天開盤照做了（不管記了沒），盤中要比的是成交後的價位。
    val step = plan(b).let { it.afterDue ?: it }
    val side = when {
      q.price <= step.addPrice && !step.guard.active && step.addShares > 0 -> PreCloseSide.ADD
      q.price >= step.cutPrice && step.cutShares > 0 -> PreCloseSide.CUT
      else -> return PreCloseOutcome.NotCrossed
    }
    sink.preClose(side, q, step, repeat = slot > 0)
    return PreCloseOutcome.Sent(side, q)
  }
}
