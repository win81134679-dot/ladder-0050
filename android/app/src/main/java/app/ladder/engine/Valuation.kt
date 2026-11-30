package app.ladder.engine

import app.ladder.Bar
import app.ladder.quote.IntradayQuote
import app.ladder.quote.Quote
import app.ladder.quote.QuoteKind
import app.ladder.quote.QuoteSource
import java.time.Instant

/** 「現在的部位值多少」用的價從哪來：盤中成交價，或最新一根日 K 的收盤。 */
sealed interface PriceBasis {
  data class Intraday(val source: QuoteSource, val at: Instant) : PriceBasis
  data class Close(val date: String) : PriceBasis
}

data class Valuation(val price: Double, val basis: PriceBasis)

/** 以 [Valuation.price] 估的持倉：[weight] 是股票占總資產的比例。 */
data class Marked(val stockValue: Double, val equity: Double, val weight: Double)

/**
 * 看「現在的部位」用哪個價。規則判斷（加碼價、減碼價、到價、建議股數、歷史）一律看收盤、不碰這個函式。
 * 盤中成交價要同時滿足：在盤中時段、報價屬於今天（假日時證交所回的是上一個交易日）、是成交價（最佳買價與昨收不算成交）、
 * 而且日 K 還沒有今天這一根；其餘一律用最新收盤的真實價。
 */
fun valuationPrice(quote: Quote?, lastBar: Bar, now: Instant): Valuation {
  val today = now.atZone(IntradayQuote.TAIPEI).toLocalDate()
  val live = quote != null &&
    quote.kind == QuoteKind.TRADE &&
    quote.price > 0 &&
    quote.date == today &&
    lastBar.date != today.toString() &&
    IntradayQuote.inMarketWindow(now)
  return if (live) Valuation(quote.price, PriceBasis.Intraday(quote.source, quote.at))
  else Valuation(lastBar.rawClose, PriceBasis.Close(lastBar.date))
}

fun mark(shares: Double, cash: Double, price: Double): Marked {
  val v = shares * price
  val e = v + cash
  return Marked(v, e, if (e > 0) v / e else 0.0)
}
