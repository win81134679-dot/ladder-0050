package app.ladder.work

import app.ladder.AppSettings
import app.ladder.Bar
import app.ladder.NextStep
import app.ladder.quote.Quote
import app.ladder.quote.QuoteKind
import app.ladder.quote.QuoteSource
import app.ladder.testing.step
import java.io.IOException
import java.time.Instant
import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Test

class PreCloseCheckTest {
  private val now = Instant.parse("2026-11-30T05:15:00Z")
  private val today = LocalDate.parse("2026-11-30")
  private val bars = listOf(Bar("2026-11-27", 92.0, 92.4, 92.4))

  private fun quote(price: Double, kind: QuoteKind = QuoteKind.TRADE, date: LocalDate = today) = Quote(price, now, QuoteSource.TWSE_MIS, kind, date)

  private fun run(
    q: () -> Quote?,
    slot: Int = 0,
    s: NextStep = step(),
    settings: AppSettings = AppSettings(),
    cached: List<Bar>? = bars,
  ): Pair<PreCloseOutcome, List<String>> {
    val sink = RecordingSink()
    return PreCloseCheck({ settings }, { cached }, { s }, q, sink, { now }).run(slot) to sink.sent
  }

  @Test fun `已過加碼價就通知，第二次標再提醒`() {
    assertEquals(listOf("preclose:ADD:false"), run({ quote(75.80) }).second)
    assertEquals(listOf("preclose:ADD:true"), run({ quote(76.00) }, slot = 1).second)
  }

  @Test fun `已過減碼價就通知`() {
    val (out, sent) = run({ quote(101.35) })
    assertEquals(PreCloseSide.CUT, (out as PreCloseOutcome.Sent).side)
    assertEquals(listOf("preclose:CUT:false"), sent)
  }

  @Test fun `兩價之間不通知`() {
    assertEquals(PreCloseOutcome.NotCrossed to emptyList<String>(), run({ quote(90.0) }))
  }

  @Test fun `保護中到加碼價也不通知（規則保護中不加碼）`() {
    assertEquals(PreCloseOutcome.NotCrossed, run({ quote(70.0) }, s = step(guardActive = true)).first)
  }

  @Test fun `報價日不是今天＝沒開盤，不通知`() {
    assertEquals(PreCloseOutcome.Skipped(PreCloseOutcome.Reason.NOT_TRADING_DAY), run({ quote(70.0, date = today.minusDays(3)) }).first)
  }

  @Test fun `只拿得到昨收不通知；買價可以`() {
    assertEquals(PreCloseOutcome.Skipped(PreCloseOutcome.Reason.NO_PRICE), run({ quote(70.0, kind = QuoteKind.PREVIOUS_CLOSE) }).first)
    assertEquals(listOf("preclose:ADD:false"), run({ quote(70.0, kind = QuoteKind.BEST_BID) }).second)
  }

  @Test fun `關掉、沒快取、時段外、報價失敗都不通知`() {
    assertEquals(PreCloseOutcome.Skipped(PreCloseOutcome.Reason.DISABLED), run({ quote(70.0) }, settings = AppSettings(notifyPreClose = false)).first)
    assertEquals(PreCloseOutcome.Skipped(PreCloseOutcome.Reason.NO_MARKET_DATA), run({ quote(70.0) }, cached = null).first)
    assertEquals(PreCloseOutcome.Skipped(PreCloseOutcome.Reason.OUT_OF_HOURS), run({ null }).first)
    assertEquals(PreCloseOutcome.Skipped(PreCloseOutcome.Reason.QUOTE_FAILED), run({ throw IOException("down") }).first)
  }
}
