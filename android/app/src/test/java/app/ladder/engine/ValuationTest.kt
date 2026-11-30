package app.ladder.engine

import app.ladder.Bar
import app.ladder.quote.Quote
import app.ladder.quote.QuoteKind
import app.ladder.quote.QuoteSource
import java.time.Instant
import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Test

class ValuationTest {
  private val bar = Bar("2026-11-27", 91.0, 91.0, rawClose = 92.40)

  private fun quote(price: Double = 91.80, date: String = "2026-11-30", kind: QuoteKind = QuoteKind.TRADE, source: QuoteSource = QuoteSource.FUGLE) =
    Quote(price, Instant.parse("2026-11-30T05:12:00Z"), source, kind, LocalDate.parse(date))

  private val midday = Instant.parse("2026-11-30T05:12:00Z")

  @Test fun `盤中有成交價就用盤中價並記下來源與時間`() {
    val v = valuationPrice(quote(), bar, midday)
    assertEquals(91.80, v.price, 0.0)
    assertEquals(PriceBasis.Intraday(QuoteSource.FUGLE, Instant.parse("2026-11-30T05:12:00Z")), v.basis)
  }

  @Test fun `盤中沒拿到價就用最新收盤`() {
    val v = valuationPrice(null, bar, midday)
    assertEquals(92.40, v.price, 0.0)
    assertEquals(PriceBasis.Close("2026-11-27"), v.basis)
  }

  @Test fun `收盤後就算還留著盤中價也用收盤`() {
    val v = valuationPrice(quote(), bar, Instant.parse("2026-11-30T09:05:00Z"))
    assertEquals(PriceBasis.Close("2026-11-27"), v.basis)
    assertEquals(92.40, v.price, 0.0)
  }

  @Test fun `開盤前用收盤`() {
    assertEquals(PriceBasis.Close("2026-11-27"), valuationPrice(quote(), bar, Instant.parse("2026-11-30T00:30:00Z")).basis)
  }

  @Test fun `週末用收盤`() {
    val sat = Instant.parse("2026-11-28T05:12:00Z")
    assertEquals(PriceBasis.Close("2026-11-27"), valuationPrice(quote(date = "2026-11-28"), bar, sat).basis)
  }

  @Test fun `盤中價是昨天的（今天休市）用收盤`() {
    val v = valuationPrice(quote(date = "2026-11-27"), bar, midday)
    assertEquals(PriceBasis.Close("2026-11-27"), v.basis)
    assertEquals(92.40, v.price, 0.0)
  }

  @Test fun `最佳買價與昨收不是成交價，不拿來估部位`() {
    assertEquals(PriceBasis.Close("2026-11-27"), valuationPrice(quote(kind = QuoteKind.BEST_BID), bar, midday).basis)
    assertEquals(PriceBasis.Close("2026-11-27"), valuationPrice(quote(kind = QuoteKind.PREVIOUS_CLOSE), bar, midday).basis)
  }

  @Test fun `日 K 已經有今天這一根就用它的收盤`() {
    val todayBar = Bar("2026-11-30", 92.0, 92.0, rawClose = 93.10)
    val v = valuationPrice(quote(), todayBar, midday)
    assertEquals(93.10, v.price, 0.0)
    assertEquals(PriceBasis.Close("2026-11-30"), v.basis)
  }

  @Test fun `證交所來源也算，標籤記的是證交所`() {
    val v = valuationPrice(quote(source = QuoteSource.TWSE_MIS), bar, midday)
    assertEquals(PriceBasis.Intraday(QuoteSource.TWSE_MIS, Instant.parse("2026-11-30T05:12:00Z")), v.basis)
  }

  @Test fun `mark 算市值、總資產與持股比例，總資產 0 時比例 0`() {
    val m = mark(1000.0, 8_000.0, 92.0)
    assertEquals(92_000.0, m.stockValue, 0.0)
    assertEquals(100_000.0, m.equity, 0.0)
    assertEquals(0.92, m.weight, 1e-12)
    assertEquals(0.0, mark(0.0, 0.0, 92.0).weight, 0.0)
  }
}
