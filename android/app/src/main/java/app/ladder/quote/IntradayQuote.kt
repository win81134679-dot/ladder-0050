package app.ladder.quote

import app.ladder.net.Http
import java.io.IOException
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

enum class QuoteSource { FUGLE, TWSE_MIS }

/** 價從哪來：成交價；還沒有成交時退到最佳買價或昨收（畫面要標示，尾盤預警不用昨收）。 */
enum class QuoteKind { TRADE, BEST_BID, PREVIOUS_CLOSE }

/** [date] 是這筆報價所屬的交易日（台北）；不是今天就表示今天沒開盤。 */
data class Quote(val price: Double, val at: Instant, val source: QuoteSource, val kind: QuoteKind, val date: LocalDate)

class QuoteException(message: String) : IOException(message)

/**
 * 盤中現價，只給顯示與尾盤預警用，正式訊號一律用 FinLab 收盤。有富果金鑰先問富果，429、金鑰錯、任何失敗都退到證交所 MIS（不用金鑰）。
 *
 * 富果 v1.0 intraday quote（2026-11-30 查 https://developer.fugle.tw/docs/data/http-api/intraday/quote ）：
 * header `X-API-KEY`；`date`（YYYY-MM-DD）、`closePrice`／`closeTime`＝最新成交價與時間、`lastPrice` 含試撮、
 * `bids[].price`、`previousClose`、`lastUpdated`；時間是 epoch 微秒。
 * 證交所 MIS getStockInfo.jsp：`msgArray[0]` 的 `z` 成交價（還沒成交是 "-"）、`b` 五檔買價以 `_` 分隔、`y` 昨收、
 * `tlong` epoch 毫秒、`d` 日期 YYYYMMDD。
 */
class IntradayQuote(
  private val http: Http = Http(ORIGINS),
  private val fugleKey: () -> String,
  private val clock: () -> Instant = Instant::now,
  private val fugleBase: String = FUGLE_BASE,
  private val misBase: String = MIS_BASE,
  private val symbol: String = "0050",
) {
  /**
   * 台北時間工作日 09:00 以前與週末回 null（不打 API）；收盤後照樣問，拿到的是今天的收盤價（FinLab 晚上才出今天那根）。
   * 兩個來源都失敗丟 [IOException]。
   */
  fun fetch(): Quote? = if (inQuoteWindow(clock())) fetchAnyTime() else null

  /** 不看時段：每日排程拿 MIS 的交易日判斷今天是不是假日。 */
  fun fetchAnyTime(): Quote {
    val key = fugleKey().trim()
    if (key.isNotEmpty()) {
      runCatching { return fugle(key) }
    }
    return mis()
  }

  /** 證交所最近一個交易日（收盤後也有）；拿不到回 null。 */
  fun latestTradeDate(): LocalDate? = runCatching { mis().date }.getOrNull()

  private fun fugle(key: String): Quote {
    val r = http.send("GET", "$fugleBase/marketdata/v1.0/stock/intraday/quote/$symbol", mapOf("X-API-KEY" to key, "Accept" to "application/json"))
    if (!r.ok) throw QuoteException("富果 HTTP ${r.status}")
    return parseFugle(r.text)
  }

  private fun mis(): Quote {
    val r = http.send("GET", "$misBase/stock/api/getStockInfo.jsp?ex_ch=tse_$symbol.tw&json=1", mapOf("Accept" to "application/json"))
    if (!r.ok) throw QuoteException("證交所 HTTP ${r.status}")
    return parseMis(r.text)
  }

  companion object {
    const val FUGLE_BASE = "https://api.fugle.tw"
    const val MIS_BASE = "https://mis.twse.com.tw"
    val ORIGINS = setOf(FUGLE_BASE, MIS_BASE)
    val TAIPEI: ZoneId = ZoneId.of("Asia/Taipei")
    private val OPEN = LocalTime.of(9, 0)
    private val CLOSE = LocalTime.of(13, 30)
    private val CLOSE_WINDOW = LocalTime.of(13, 35)
    private val JSON = Json { ignoreUnknownKeys = true }

    fun inMarketWindow(now: Instant): Boolean {
      val t = now.atZone(TAIPEI)
      if (t.dayOfWeek == DayOfWeek.SATURDAY || t.dayOfWeek == DayOfWeek.SUNDAY) return false
      val lt = t.toLocalTime()
      return !lt.isBefore(OPEN) && !lt.isAfter(CLOSE_WINDOW)
    }

    /** 工作日 09:00 以後（含收盤後）：盤中問成交價，收盤後問今天的收盤價。 */
    fun inQuoteWindow(now: Instant): Boolean {
      val t = now.atZone(TAIPEI)
      if (t.dayOfWeek == DayOfWeek.SATURDAY || t.dayOfWeek == DayOfWeek.SUNDAY) return false
      return !t.toLocalTime().isBefore(OPEN)
    }

    /** 成交時間在 13:30 以後＝今天的收盤價（不會再變）。 */
    fun isClosing(at: Instant): Boolean = !at.atZone(TAIPEI).toLocalTime().isBefore(CLOSE)

    /**
     * 這筆報價能不能當「今天的價」用：今天的、在 [inQuoteWindow] 裡、而且日 K 還沒有今天這一根。
     * FinLab 約 19:00 後才出今天的收盤，這段時間用富果／證交所的收盤，不跳回上一個交易日。
     */
    fun isToday(q: Quote, lastBarDate: String, now: Instant): Boolean {
      val today = now.atZone(TAIPEI).toLocalDate()
      return q.date == today && lastBarDate != today.toString() && inQuoteWindow(now)
    }

    fun parseFugle(text: String): Quote {
      val o = obj(text, "富果")
      val date = o.str("date")?.let { runCatching { LocalDate.parse(it) }.getOrNull() } ?: throw QuoteException("富果回應沒有 date")
      val updated = o.long("lastUpdated")?.let(::micros)
      o.num("closePrice")?.let { return Quote(it, o.long("closeTime")?.let(::micros) ?: updated ?: date.atStartOfDay(TAIPEI).toInstant(), QuoteSource.FUGLE, QuoteKind.TRADE, date) }
      val at = updated ?: date.atStartOfDay(TAIPEI).toInstant()
      o.num("lastPrice")?.let { return Quote(it, at, QuoteSource.FUGLE, QuoteKind.TRADE, date) }
      (o["bids"] as? JsonArray)?.firstOrNull()?.let { (it as? JsonObject)?.num("price") }?.let { return Quote(it, at, QuoteSource.FUGLE, QuoteKind.BEST_BID, date) }
      o.num("previousClose")?.let { return Quote(it, at, QuoteSource.FUGLE, QuoteKind.PREVIOUS_CLOSE, date) }
      throw QuoteException("富果回應沒有任何價")
    }

    fun parseMis(text: String): Quote {
      val root = obj(text, "證交所")
      val row = (root["msgArray"] as? JsonArray)?.firstOrNull() as? JsonObject ?: throw QuoteException("證交所回應沒有 msgArray")
      val date = row.str("d")?.let { runCatching { LocalDate.parse(it, DateTimeFormatter.BASIC_ISO_DATE) }.getOrNull() }
        ?: throw QuoteException("證交所回應沒有日期")
      val at = row.str("tlong")?.toLongOrNull()?.let(Instant::ofEpochMilli) ?: date.atStartOfDay(TAIPEI).toInstant()
      row.str("z")?.toPositiveOrNull()?.let { return Quote(it, at, QuoteSource.TWSE_MIS, QuoteKind.TRADE, date) }
      row.str("b")?.split('_')?.firstNotNullOfOrNull { it.toPositiveOrNull() }?.let { return Quote(it, at, QuoteSource.TWSE_MIS, QuoteKind.BEST_BID, date) }
      row.str("y")?.toPositiveOrNull()?.let { return Quote(it, at, QuoteSource.TWSE_MIS, QuoteKind.PREVIOUS_CLOSE, date) }
      throw QuoteException("證交所回應沒有任何價")
    }

    private fun obj(text: String, who: String): JsonObject =
      runCatching { JSON.parseToJsonElement(text).jsonObject }.getOrElse { throw QuoteException("${who}回應不是 JSON 物件") }

    private fun micros(v: Long): Instant = Instant.ofEpochSecond(v / 1_000_000, (v % 1_000_000) * 1_000)

    private fun JsonObject.str(k: String): String? = this[k]?.let { runCatching { it.jsonPrimitive.contentOrNull }.getOrNull() }

    private fun JsonObject.num(k: String): Double? = this[k]?.let { runCatching { it.jsonPrimitive.doubleOrNull }.getOrNull() }?.takeIf { it > 0 }

    private fun JsonObject.long(k: String): Long? = this[k]?.let { runCatching { it.jsonPrimitive.longOrNull }.getOrNull() }

    private fun String.toPositiveOrNull(): Double? = trim().toDoubleOrNull()?.takeIf { it > 0 }
  }
}
