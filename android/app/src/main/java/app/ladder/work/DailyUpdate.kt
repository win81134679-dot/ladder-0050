package app.ladder.work

import app.ladder.AppSettings
import app.ladder.Bar
import app.ladder.NextStep
import app.ladder.data.MarketSnapshot
import app.ladder.quote.IntradayQuote
import java.time.Instant
import java.time.LocalDate

sealed interface DailyOutcome {
  data class Updated(val step: NextStep, val dueSent: Boolean, val dailySent: Boolean) : DailyOutcome
  /** 還沒出今天的資料：[nextAttempt] 小時後再試。 */
  data class RetryLater(val nextAttempt: Int, val reason: String) : DailyOutcome
  /** 證交所說今天沒開盤，不必等資料。 */
  data object Holiday : DailyOutcome
  data class Failed(val reason: String) : DailyOutcome
  /** 還沒填 FinLab token 或關掉了每天更新。 */
  data object Skipped : DailyOutcome
}

/**
 * 每日更新一次的決定：抓 FinLab → 有今天的資料就算下一步並通知；沒有就先問證交所今天有沒有開盤（沒開盤就不等，省 FinLab 配額），
 * 有開盤就 1 小時後再試，第 [MAX_ATTEMPTS] 次還是沒有才通知「抓不到資料」。
 * 每次呼叫只看這次抓到的與 [attempt]，不記得上一次，所以 WorkManager 重跑同一次也只會走到同一個結果。
 */
class DailyUpdate(
  private val settings: () -> AppSettings,
  private val refresh: () -> MarketSnapshot,
  private val plan: (List<Bar>) -> NextStep,
  private val sink: NotificationSink,
  private val latestTradeDate: () -> LocalDate?,
  private val clock: () -> Instant = Instant::now,
  /** 算到價之前先跟雲端同步一輪（別台記的成交才算得進來）；同步出錯不影響通知。 */
  private val syncFirst: () -> Unit = {},
) {
  fun run(attempt: Int): DailyOutcome {
    runCatching { syncFirst() }
    val s = settings()
    if (!s.dailyUpdate || s.finlabToken.isBlank()) return DailyOutcome.Skipped
    val today = clock().atZone(IntradayQuote.TAIPEI).toLocalDate()
    val snap = try {
      refresh()
    } catch (e: Exception) {
      return retryOrFail(attempt, e.message ?: e::class.java.simpleName)
    }
    val last = LocalDate.parse(snap.bars.last().date)
    if (last.isBefore(today)) {
      val traded = runCatching { latestTradeDate() }.getOrNull()
      if (traded != null && traded.isBefore(today)) return DailyOutcome.Holiday
      return retryOrFail(attempt, "今天的收盤還沒出來（資料到 ${last}）")
    }
    val step = plan(snap.bars)
    val dueSent = s.notifyDue && step.due != null
    if (dueSent) sink.due(step)
    if (s.notifyDaily) sink.daily(step, snap.bars.getOrNull(snap.bars.lastIndex - 1)?.rawClose)
    return DailyOutcome.Updated(step, dueSent, s.notifyDaily)
  }

  private fun retryOrFail(attempt: Int, reason: String): DailyOutcome {
    if (attempt < MAX_ATTEMPTS) return DailyOutcome.RetryLater(attempt + 1, reason)
    sink.fetchFailed(reason)
    return DailyOutcome.Failed(reason)
  }

  companion object {
    const val MAX_ATTEMPTS = 3
  }
}
