package app.ladder.watch

import app.ladder.Action
import app.ladder.Bar
import app.ladder.Guard
import app.ladder.NextStep
import app.ladder.Rules
import app.ladder.engine.Marked
import app.ladder.engine.PriceBasis
import app.ladder.engine.mark
import app.ladder.engine.valuationPrice
import app.ladder.quote.IntradayQuote
import app.ladder.quote.Quote
import app.ladder.quote.QuoteKind
import app.ladder.quote.QuoteSource
import app.ladder.ui.Fmt
import app.ladder.ui.Plan
import app.ladder.ui.Texts
import app.ladder.ui.holdings
import app.ladder.watchlink.Due
import app.ladder.watchlink.Entry
import app.ladder.watchlink.GuardLine
import app.ladder.watchlink.Holdings
import app.ladder.watchlink.Level
import app.ladder.watchlink.Live
import app.ladder.watchlink.Tone
import app.ladder.watchlink.WatchSummary
import app.ladder.work.NotificationText
import java.time.Instant
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import kotlin.math.abs
import kotlin.math.roundToLong

/**
 * 首頁「現在看到的」縮短成手錶那一份。跟 HomeScreen 同一套來源：卡片用 `afterDue ?: step`、持股環用 [valuationPrice]、
 * 文字用 Fmt／Texts／NotificationText，所以兩邊不會各說各話。
 */
object WatchSummaries {
  private val MD: DateTimeFormatter = DateTimeFormatter.ofPattern("MM-dd")
  private val HM: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")
  private const val NB = Fmt.NB

  fun build(p: Plan, rules: Rules, lastBar: Bar, quote: Quote?, now: Instant): WatchSummary {
    val step = p.step
    val today = now.atZone(IntradayQuote.TAIPEI).toLocalDate()
    val q = quote?.takeIf { it.date == today && IntradayQuote.inMarketWindow(now) }
    val levels = step.afterDue ?: step
    val afterFill = step.afterDue != null
    return WatchSummary(
      generatedAt = now.toString(),
      asOf = step.asOf,
      close = step.close,
      closeText = Fmt.price(step.close),
      asOfText = "${md(step.asOf)}${NB}收盤",
      live = q?.let(::live),
      holdings = holdings(p, lastBar, quote, now),
      add = level(true, levels, afterFill, q),
      cut = level(false, levels, afterFill, q),
      due = due(step),
      guard = if (rules.guard == Guard.NONE) null else GuardLine(Texts.guardHeadline(rules.guard, step.guard.active, rules.floorWeight), step.guard.active),
      entry = entry(step),
    )
  }

  private fun live(q: Quote): Live {
    val src = if (q.source == QuoteSource.FUGLE) "富果" else "證交所"
    val kind = when (q.kind) {
      QuoteKind.TRADE -> ""
      QuoteKind.BEST_BID -> "最佳買價 "
      QuoteKind.PREVIOUS_CLOSE -> "昨收 "
    }
    val t = q.at.atZone(IntradayQuote.TAIPEI).format(HM)
    return Live(q.price, src, q.at.toString(), "盤中$NB$kind${Fmt.price(q.price)}（$src$NB$t）")
  }

  private fun holdings(p: Plan, lastBar: Bar, quote: Quote?, now: Instant): Holdings {
    val step = p.step
    val v = valuationPrice(quote, lastBar, now)
    val m = p.holdings()?.let { (sh, cash) -> mark(sh, cash, v.price) } ?: Marked(step.weightNow * step.equity, step.equity, step.weightNow)
    val short = when (v.basis) {
      is PriceBasis.Intraday -> "依盤中$NB${Fmt.price(v.price)}"
      is PriceBasis.Close -> Texts.valuationNote(v)
    }
    return Holdings(
      weight = m.weight,
      stockValue = m.stockValue,
      cash = m.equity - m.stockValue,
      equity = m.equity,
      weightText = Fmt.pct(m.weight),
      equityText = "約$NB${Fmt.wan(m.equity)}",
      basisText = Texts.valuationNote(v),
      basisShort = short,
      isEntryPlan = !p.real,
    )
  }

  private fun level(add: Boolean, s: NextStep, afterFill: Boolean, q: Quote?): Level {
    val price = if (add) s.addPrice else s.cutPrice
    val shares = if (add) s.addShares else s.cutShares
    val after = if (add) s.weightAfterAdd else s.weightAfterCut
    val blocked = add && s.guard.active
    val dist = price / s.close - 1
    val live = q?.let { price / it.price - 1 }
    val acting = !blocked && shares > 0
    val action = when {
      blocked -> "保護中：到價也不買"
      shares <= 0 -> if (add) "預備金不夠買 1 股" else "沒有股票可賣"
      else -> "${if (add) "買" else "賣"} ${Fmt.sh(shares)}"
    }
    return Level(
      title = (if (afterFill) "成交後的" else "") + (if (add) "下次加碼" else "下次減碼"),
      price = price,
      priceText = Fmt.price(price),
      boundText = "${Fmt.price(price)}$NB${if (add) "以下" else "以上"}",
      distClose = dist,
      distCloseText = Fmt.pct(dist, sign = true),
      distLive = live,
      distLiveText = live?.let(NotificationText::signedPct),
      shares = shares,
      actionText = action,
      weightAfter = after,
      weightText = if (acting) NotificationText.weights(s.weightNow, after) else null,
      blocked = blocked,
    )
  }

  private fun due(step: NextStep): Due? {
    val d = step.due ?: return null
    val buy = d.amount > 0
    val tone = when (d.action) {
      Action.CUT -> Tone.CUT
      Action.DERISK, Action.RESTORE -> Tone.GUARD
      else -> if (buy) Tone.ADD else Tone.CUT
    }
    val title = when (d.action) {
      Action.DERISK -> "今天保護觸發"
      Action.RESTORE -> "今天保護解除"
      else -> if (buy) "今天到加碼價" else "今天到減碼價"
    }
    val shares = abs(d.sharesDelta).roundToLong()
    val fill = NotificationText.nextTradingDay(LocalDate.parse(step.asOf))
    return Due(
      title = title,
      tone = tone,
      shares = shares,
      fillDate = fill.toString(),
      actionText = "${openText(fill)}${if (buy) "買" else "賣"} ${Fmt.sh(shares)}",
      weightText = NotificationText.weights(d.weightBefore, d.weightAfter),
    )
  }

  private fun entry(step: NextStep): Entry? {
    val e = step.entry ?: return null
    val fill = NotificationText.nextTradingDay(LocalDate.parse(step.asOf))
    val action = if (e.shares > 0) "${openText(fill)}買 ${Fmt.sh(e.shares)}${Fmt.about(e.shares.toDouble(), e.price)}" else "投入$NB${Fmt.wan(e.invest)}${NB}買不起 1 股"
    return Entry("今天進場（投入$NB${Fmt.wan(e.invest)}）", e.shares, e.shares * e.price, e.invest, action)
  }

  /** 「週二 12-01 開盤」：手錶寬度放不下「下個交易日（…）」，日期照日曆算、只跳週末（同手機）。 */
  private fun openText(d: LocalDate): String = "週${NotificationText.weekday(d)}$NB${d.format(MD)} 開盤"

  private fun md(iso: String): String = runCatching { LocalDate.parse(iso).format(MD) }.getOrDefault(iso)
}
