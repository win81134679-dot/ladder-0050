package app.ladder.wear

import app.ladder.watchlink.Decoded
import app.ladder.watchlink.Tone
import app.ladder.watchlink.WatchCodec
import app.ladder.watchlink.WatchSummary
import java.time.DayOfWeek
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** 手錶三個介面（App、Tile、小格）要畫的東西；每個介面都要處理「還沒收到」與「手機版本比較新」。 */
sealed interface WatchView {
  data object Empty : WatchView
  data object NeedsUpdate : WatchView
  data class Ready(val summary: WatchSummary, val stale: Boolean, val footer: String) : WatchView
}

const val NB = ' '
/** 「加減碼」中間放 U+2060（不可斷的零寬字），折行不會把它切開（同手機 Fmt.keep）。 */
const val EMPTY_MESSAGE = "打開手機的 0050\u00A0加\u2060減\u2060碼\u00A0App 一次"
const val TOO_NEW_MESSAGE = "手機的 App 比較新，請更新手錶 App"
const val STALE_FOOTER = "手機沒有更新，打開手機 App"

val TAIPEI: ZoneId = ZoneId.of("Asia/Taipei")
private val OPEN: LocalTime = LocalTime.of(9, 0)
private val CLOSE: LocalTime = LocalTime.of(13, 30)

/**
 * 今天的收盤從幾點起算「應該要有」：FinLab 約 19:00 後才出當天資料，手機預設 19:30 抓、抓不到 1 小時後再試，所以留到 21:00。
 * 國定假日手錶跟手機一樣不知道，那天傍晚會提醒「沒有更新」。
 */
private val CLOSE_EXPECTED: LocalTime = LocalTime.of(21, 0)
private val STALE_AFTER: Duration = Duration.ofMinutes(30)
private val HM: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")
private val MD_HM: DateTimeFormatter = DateTimeFormatter.ofPattern("MM-dd HH:mm")

/** Data Layer 上這條路徑的每一份（通常只有手機那份）挑最新產生的；全部讀不懂就當沒收到。 */
fun viewOf(items: List<ByteArray>, now: Instant): WatchView {
  val decoded = items.map(WatchCodec::decode)
  val ok = decoded.filterIsInstance<Decoded.Ok>().map { it.summary }.maxByOrNull { runCatching { Instant.parse(it.generatedAt) }.getOrDefault(Instant.EPOCH) }
  if (ok == null) return if (decoded.any { it is Decoded.TooNew }) WatchView.NeedsUpdate else WatchView.Empty
  val stale = isStale(ok, now)
  return WatchView.Ready(ok, stale, if (stale) STALE_FOOTER else updatedText(ok, now))
}

/**
 * 盤中（交易日 09:00～13:30）超過 30 分鐘沒推新的，或收盤資料不是最新一個交易日，就提醒打開手機。
 * 盤中的 30 分鐘從開盤或上次推送較晚的那個算：手機背景每 15 分鐘才推一次，開盤那一刻還沒推不算沒更新。
 */
fun isStale(s: WatchSummary, now: Instant): Boolean {
  val local = now.atZone(TAIPEI)
  val generated = runCatching { Instant.parse(s.generatedAt) }.getOrNull() ?: return true
  val today = local.toLocalDate()
  val t = local.toLocalTime()
  if (isWeekday(today) && !t.isBefore(OPEN) && !t.isAfter(CLOSE)) {
    val opened = today.atTime(OPEN).atZone(TAIPEI).toInstant()
    val since = if (generated.isAfter(opened)) generated else opened
    if (Duration.between(since, now) > STALE_AFTER) return true
  }
  val asOf = runCatching { LocalDate.parse(s.asOf) }.getOrNull() ?: return true
  return asOf.isBefore(latestExpectedClose(local.toLocalDate(), t))
}

/** 現在應該已經有哪一天的收盤：工作日 21:00 以後是今天，其餘是前一個工作日。 */
fun latestExpectedClose(today: LocalDate, time: LocalTime): LocalDate {
  if (isWeekday(today) && !time.isBefore(CLOSE_EXPECTED)) return today
  var d = today.minusDays(1)
  while (!isWeekday(d)) d = d.minusDays(1)
  return d
}

private fun isWeekday(d: LocalDate) = d.dayOfWeek != DayOfWeek.SATURDAY && d.dayOfWeek != DayOfWeek.SUNDAY

private val MARKET_REFRESH: Duration = Duration.ofMinutes(15)

/**
 * Tile 多久後自己重拉一次（省電：手機推新資料時另外會叫醒它）。盤中每 15 分鐘，手機斷線時「沒有更新」才出現得了；
 * 其他時間睡到下一個可能變成沒更新的時點（交易日 09:30、21:00），多留 1 分鐘免得剛好卡在邊界。
 */
fun tileRefreshAfter(now: Instant): Duration {
  val local = now.atZone(TAIPEI)
  val today = local.toLocalDate()
  val t = local.toLocalTime()
  if (isWeekday(today) && !t.isBefore(OPEN) && t.isBefore(CLOSE)) return MARKET_REFRESH
  var d = today
  while (true) {
    if (isWeekday(d)) {
      for (point in listOf(OPEN.plus(STALE_AFTER), CLOSE_EXPECTED)) {
        val at = d.atTime(point).atZone(TAIPEI).toInstant()
        if (at.isAfter(now)) return Duration.between(now, at).plusMinutes(1)
      }
    }
    d = d.plusDays(1)
  }
}

/** 「手機 13:12 更新」；不是今天產生的寫日期。 */
fun updatedText(s: WatchSummary, now: Instant): String {
  val at = runCatching { Instant.parse(s.generatedAt) }.getOrNull()?.atZone(TAIPEI) ?: return STALE_FOOTER
  val sameDay = at.toLocalDate() == now.atZone(TAIPEI).toLocalDate()
  return "手機$NB${at.format(if (sameDay) HM else MD_HM)}${NB}更新"
}

/** Tile 的內容：[header] 有到價時是「今天到加碼價」，否則是更新時間或提醒。 */
data class TileModel(
  val header: String,
  val headerTone: Tone?,
  val weight: Float,
  val weightText: String,
  val dashed: Boolean,
  val addLine: String,
  val cutLine: String,
  /** 環下第一行「未實現損益 +6,858 元」（[pnlTone] 賺紅賠綠），進場試算時 null。 */
  val pnlLine: String? = null,
  val pnlTone: Tone? = null,
  /** 環下第二行「持股 69%」，只在中央放未實現損益 % 時有。 */
  val weightLine: String? = null,
  /** 環中央：未實現損益「+6.9%」（[centerTone] 賺紅賠綠），沒有時持股 %。環的弧線一律是持股。 */
  val centerText: String = weightText,
  val centerTone: Tone? = null,
)

fun tileModel(v: WatchView.Ready): TileModel {
  val s = v.summary
  val due = s.due
  return TileModel(
    header = due?.title ?: v.footer,
    headerTone = due?.tone,
    weight = s.holdings.weight.toFloat().coerceIn(0f, 1f),
    weightText = s.holdings.weightText,
    dashed = s.holdings.isEntryPlan,
    addLine = "加碼$NB${s.add.priceText}$NB${s.add.distCloseText}",
    cutLine = "減碼$NB${s.cut.priceText}$NB${s.cut.distCloseText}",
    pnlLine = s.holdings.pnlText,
    pnlTone = pnlTone(s.holdings.pnl),
    weightLine = s.holdings.pnlPctText?.let { "持股$NB${s.holdings.weightText}" },
    centerText = s.holdings.pnlPctText ?: s.holdings.weightText,
    centerTone = s.holdings.pnlPctText?.let { pnlTone(s.holdings.pnl) },
  )
}

private fun pnlTone(pnl: Double?): Tone? = pnl?.let { if (it >= 0.5) Tone.ADD else if (it <= -0.5) Tone.CUT else null }

/** 錶面小格的三種文字；沒有資料時 [ready] 為 false，畫面顯示「--」。 */
data class ComplicationTexts(val ready: Boolean, val title: String, val short: String, val long: String, val percent: Float, val description: String)

fun complicationTexts(v: WatchView): ComplicationTexts = when (v) {
  is WatchView.Ready -> {
    val s = v.summary
    ComplicationTexts(
      ready = true,
      title = "0050",
      short = s.holdings.pnlPctText ?: s.holdings.weightText,
      long = "加碼$NB${s.add.priceText}／減碼$NB${s.cut.priceText}",
      percent = (s.holdings.weight * 100).toFloat().coerceIn(0f, 100f),
      description = "0050 ${s.holdings.pnlPctText?.let { "未實現損益 $it，" } ?: ""}持股 ${s.holdings.weightText}，加碼 ${s.add.priceText}、減碼 ${s.cut.priceText}",
    )
  }
  WatchView.Empty, WatchView.NeedsUpdate -> ComplicationTexts(false, "0050", "--", "打開手機 App", 0f, "0050 加減碼：還沒有資料")
}
