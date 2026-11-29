package app.ladder.work

import app.ladder.Action
import app.ladder.NextStep
import app.ladder.quote.Quote
import app.ladder.quote.QuoteKind
import app.ladder.quote.IntradayQuote
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToLong

data class NotificationContent(val title: String, val body: String)

enum class PreCloseSide { ADD, CUT }

/** 通知的文字，正本在 docs/畫面.md〈通知文字〉與〈正本文字與一致性規則〉。純函式，畫面要顯示同一句時也呼叫這裡。 */
object NotificationText {
  /** 不換行空格：數字與單位、標籤與數值黏在一起，折行才不會切在中間。 */
  const val NB = " "

  fun due(step: NextStep): NotificationContent? {
    val d = step.due ?: return null
    val shares = abs(d.sharesDelta).roundToLong()
    // 括號金額＝顯示的股數×價格（以今天收盤估），不是預算。
    val money = money(shares * step.close)
    val weights = weights(d.weightBefore, d.weightAfter)
    val open = nextOpen(LocalDate.parse(step.asOf))
    val qty = sharesText(shares)
    return when (d.action) {
      Action.ADD -> NotificationContent(
        "0050 到加碼價",
        "今天收盤 ${price(step.close)} ≤ ${price(step.addPrice)}。${open}買 $qty（約$NB$money），$weights。",
      )
      Action.CUT -> NotificationContent(
        "0050 到減碼價",
        "今天收盤 ${price(step.close)} ≥ ${price(step.cutPrice)}。${open}賣 $qty（約$NB$money），$weights。",
      )
      Action.DERISK -> NotificationContent(
        "0050 崩盤保護觸發",
        "今天收盤 ${price(step.close)}，保護觸發。${open}賣 $qty（約$NB$money），$weights。",
      )
      Action.RESTORE -> NotificationContent(
        "0050 崩盤保護解除",
        "今天收盤 ${price(step.close)}，保護解除。${open}買 $qty（約$NB$money），$weights。",
      )
      else -> {
        val verb = if (d.amount >= 0) "買" else "賣"
        NotificationContent("0050 下個交易日開盤要${verb}", "今天收盤 ${price(step.close)}。${open}${verb} $qty（約$NB$money），$weights。")
      }
    }
  }

  fun preClose(side: PreCloseSide, quote: Quote, step: NextStep, repeat: Boolean): NotificationContent {
    val at = quote.at.atZone(IntradayQuote.TAIPEI)
    val time = at.format(HHMM)
    val open = nextOpen(at.toLocalDate())
    val label = when (quote.kind) {
      QuoteKind.TRADE -> "現價"
      QuoteKind.BEST_BID -> "買價"
      QuoteKind.PREVIOUS_CLOSE -> "昨收"
    }
    val again = if (repeat) "（再提醒）" else ""
    return when (side) {
      PreCloseSide.ADD -> NotificationContent(
        "0050 盤中已過加碼價$again",
        "$time $label ${price(quote.price)} ≤ 加碼價 ${price(step.addPrice)}。收盤若仍在價下，${open}買 ${sharesText(step.addShares)}；" +
          "要今天買就現在買 ${sharesText(step.addShares)}（約$NB${money(step.addShares * quote.price)}）。",
      )
      PreCloseSide.CUT -> NotificationContent(
        "0050 盤中已過減碼價$again",
        "$time $label ${price(quote.price)} ≥ 減碼價 ${price(step.cutPrice)}。收盤若仍在價上，${open}賣 ${sharesText(step.cutShares)}；" +
          "要今天賣就現在賣 ${sharesText(step.cutShares)}（約$NB${money(step.cutShares * quote.price)}）。",
      )
    }
  }

  /** [previousClose] 是前一個交易日的真實收盤，沒有就不寫漲跌。 */
  fun daily(step: NextStep, previousClose: Double?): NotificationContent {
    val change = previousClose?.takeIf { it > 0 }?.let { "（${signedPct(step.close / it - 1)}）" } ?: ""
    return NotificationContent(
      "0050 今日收盤",
      "0050 收 ${price(step.close)}$change。加碼價 ${price(step.addPrice)}（${signedPct(step.addPrice / step.close - 1)}）、" +
        "減碼價 ${price(step.cutPrice)}（${signedPct(step.cutPrice / step.close - 1)}）。",
    )
  }

  fun fetchFailed(reason: String): NotificationContent =
    NotificationContent("0050 更新失敗", "FinLab 今天抓不到資料：$reason。到 App 按更新再試。")

  /** [amount] 0 表示沒設建議金額。 */
  fun depositReminder(amount: Double): NotificationContent = NotificationContent(
    "0050 入金提醒",
    (if (amount > 0) "今天是每月入金日，建議入 ${money(amount)}。" else "今天是每月入金日。") +
      "入金後到 App「帳戶」按「入金／出金」記一筆，App 會算下個交易日開盤要買幾股。",
  )

  /** 週末跳到週一；國定假日 App 不知道，括號裡的日期讓人自己核對。 */
  fun nextTradingDay(from: LocalDate): LocalDate {
    var d = from.plusDays(1)
    while (d.dayOfWeek == DayOfWeek.SATURDAY || d.dayOfWeek == DayOfWeek.SUNDAY) d = d.plusDays(1)
    return d
  }

  /** 「下個交易日（週一 12-01）開盤」；[from] 是訊號日或今天。 */
  fun nextOpen(from: LocalDate): String {
    val d = nextTradingDay(from)
    return "下個交易日（週${weekday(d)}$NB${d.format(MD)}）開盤"
  }

  fun weekday(d: LocalDate): String = when (d.dayOfWeek) {
    DayOfWeek.MONDAY -> "一"
    DayOfWeek.TUESDAY -> "二"
    DayOfWeek.WEDNESDAY -> "三"
    DayOfWeek.THURSDAY -> "四"
    DayOfWeek.FRIDAY -> "五"
    DayOfWeek.SATURDAY -> "六"
    DayOfWeek.SUNDAY -> "日"
  }

  fun sharesText(n: Long): String = String.format(Locale.US, "%,d", n) + NB + "股"

  fun weights(before: Double, after: Double): String = "持股$NB${pct(before)}$NB→$NB${pct(after)}"

  fun price(v: Double): String = String.format(Locale.US, "%.2f", v)

  fun pct(v: Double): String = String.format(Locale.US, "%.0f%%", v * 100)

  /** 正數帶 +，負數用數學減號 −（跟畫面規格一致）。 */
  fun signedPct(v: Double): String {
    val s = String.format(Locale.US, "%.1f%%", abs(v) * 100)
    return when {
      s == "0.0%" -> s
      v > 0 -> "+$s"
      else -> "−$s"
    }
  }

  /** 一萬以上寫「5.5 萬」，以下寫「3,200 元」；數字與單位之間是不換行空格。 */
  fun money(v: Double): String =
    if (v >= 10_000) String.format(Locale.US, "%.1f${NB}萬", v / 10_000) else String.format(Locale.US, "%,.0f${NB}元", v)

  private val HHMM: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")
  private val MD: DateTimeFormatter = DateTimeFormatter.ofPattern("MM-dd")
}
