package app.ladder.wear

import android.app.PendingIntent
import android.content.Intent
import androidx.wear.watchface.complications.data.ComplicationData
import androidx.wear.watchface.complications.data.ComplicationType
import androidx.wear.watchface.complications.data.LongTextComplicationData
import androidx.wear.watchface.complications.data.PlainComplicationText
import androidx.wear.watchface.complications.data.RangedValueComplicationData
import androidx.wear.watchface.complications.data.ShortTextComplicationData
import androidx.wear.watchface.complications.datasource.ComplicationRequest
import androidx.wear.watchface.complications.datasource.SuspendingComplicationDataSourceService
import app.ladder.watchlink.GuardLine
import app.ladder.watchlink.Holdings
import app.ladder.watchlink.Level
import app.ladder.watchlink.WatchSummary

/** 持股 %（SHORT_TEXT、RANGED_VALUE）與加碼／減碼價（LONG_TEXT）。manifest 的更新週期是 0：只在手機推新資料時被叫來重拉。 */
class LadderComplicationService : SuspendingComplicationDataSourceService() {
  override suspend fun onComplicationRequest(request: ComplicationRequest): ComplicationData? =
    build(request.complicationType, complicationTexts(WatchBoard.read(this)))

  override fun getPreviewData(type: ComplicationType): ComplicationData? = build(type, complicationTexts(PREVIEW))

  private fun build(type: ComplicationType, t: ComplicationTexts): ComplicationData? {
    val description = plain(t.description)
    val tap = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
    return when (type) {
      ComplicationType.SHORT_TEXT ->
        ShortTextComplicationData.Builder(plain(t.short), description).setTitle(plain(t.title)).setTapAction(tap).build()
      ComplicationType.RANGED_VALUE ->
        RangedValueComplicationData.Builder(value = t.percent, min = 0f, max = 100f, contentDescription = description)
          .setText(plain(t.short))
          .setTitle(plain(t.title))
          .setTapAction(tap)
          .build()
      ComplicationType.LONG_TEXT ->
        LongTextComplicationData.Builder(plain(t.long), description).setTitle(plain(t.title)).setTapAction(tap).build()
      else -> null
    }
  }

  private fun plain(s: String) = PlainComplicationText.Builder(s).build()

  private companion object {
    /** 錶面挑選小格時的預覽：用規格的例子，不是真資料。 */
    val PREVIEW = WatchView.Ready(
      WatchSummary(
        generatedAt = "2026-11-27T05:12:00Z", asOf = "2026-11-27", close = 92.40, closeText = "92.40", asOfText = "11-27${NB}收盤", live = null,
        holdings = Holdings(0.69, 118_000.0, 53_000.0, 171_000.0, "69%", "約${NB}17.1${NB}萬", "依${NB}11-27${NB}收盤", "依${NB}11-27${NB}收盤", false),
        add = Level("下次加碼", 76.00, "76.00", "76.00${NB}以下", -0.177, "−17.7%", null, null, 721, "買 721${NB}股", 0.82, null, false),
        cut = Level("下次減碼", 101.35, "101.35", "101.35${NB}以上", 0.097, "+9.7%", null, null, 519, "賣 519${NB}股", 0.56, null, false),
        due = null, guard = GuardLine("空頭停止加碼：沒有觸發", false), entry = null,
      ),
      stale = false,
      footer = "",
    )
  }
}
