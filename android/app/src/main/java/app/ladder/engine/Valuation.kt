package app.ladder.engine

import app.ladder.Bar
import app.ladder.quote.IntradayQuote
import app.ladder.quote.Quote
import app.ladder.quote.QuoteKind
import app.ladder.quote.QuoteSource
import java.time.Instant

/** 「現在的部位值多少」用的價從哪來：今天的成交價（盤中，或收盤後 FinLab 還沒出今天那根前的收盤價），或最新一根日 K 的收盤。 */
sealed interface PriceBasis {
  data class Intraday(val source: QuoteSource, val at: Instant) : PriceBasis {
    /** 成交時間 13:30 以後：這是今天的收盤價。 */
    val closing: Boolean get() = IntradayQuote.isClosing(at)
  }
  data class Close(val date: String) : PriceBasis
}

data class Valuation(val price: Double, val basis: PriceBasis)

/** 以 [Valuation.price] 估的持倉：[weight] 是股票占總資產的比例。 */
data class Marked(val stockValue: Double, val equity: Double, val weight: Double)

/**
 * 看「現在的部位」用哪個價。規則判斷（加碼價、減碼價、到價、建議股數、歷史）一律看收盤、不碰這個函式。
 * 今天的成交價要同時滿足：工作日 09:00 以後、報價屬於今天（假日時證交所回的是上一個交易日）、是成交價（最佳買價與昨收不算成交）、
 * 而且日 K 還沒有今天這一根（收盤後到 FinLab 晚上出資料前，用的就是富果／證交所的今天收盤）；其餘一律用最新收盤的真實價。
 */
fun valuationPrice(quote: Quote?, lastBar: Bar, now: Instant): Valuation {
  val live = quote != null &&
    quote.kind == QuoteKind.TRADE &&
    quote.price > 0 &&
    IntradayQuote.isToday(quote, lastBar.date, now)
  return if (live) Valuation(quote.price, PriceBasis.Intraday(quote.source, quote.at))
  else Valuation(lastBar.rawClose, PriceBasis.Close(lastBar.date))
}

fun mark(shares: Double, cash: Double, price: Double): Marked {
  val v = shares * price
  val e = v + cash
  return Marked(v, e, if (e > 0) v / e else 0.0)
}
