package app.ladder.wear

import android.content.Context
import androidx.wear.protolayout.ActionBuilders
import androidx.wear.protolayout.DimensionBuilders.dp
import androidx.wear.protolayout.DimensionBuilders.expand
import androidx.wear.protolayout.LayoutElementBuilders
import androidx.wear.protolayout.LayoutElementBuilders.LayoutElement
import androidx.wear.protolayout.ModifiersBuilders.Clickable
import androidx.wear.protolayout.TimelineBuilders.Timeline
import androidx.wear.protolayout.layout.box
import androidx.wear.protolayout.layout.column
import androidx.wear.protolayout.layout.spacer
import androidx.wear.protolayout.material3.MaterialScope
import androidx.wear.protolayout.material3.ProgressIndicatorColors
import androidx.wear.protolayout.material3.Typography
import androidx.wear.protolayout.material3.circularProgressIndicator
import androidx.wear.protolayout.material3.primaryLayout
import androidx.wear.protolayout.material3.segmentedCircularProgressIndicator
import androidx.wear.protolayout.material3.text
import androidx.wear.protolayout.modifiers.clickable
import androidx.wear.protolayout.types.LayoutColor
import androidx.wear.protolayout.types.argb
import androidx.wear.protolayout.types.layoutString
import androidx.wear.tiles.Material3TileService
import androidx.wear.tiles.RequestBuilders.TileRequest
import androidx.wear.tiles.TileBuilders.Tile
import androidx.wear.tiles.tile
import app.ladder.watchlink.Tone
import java.time.Instant
import kotlin.time.toKotlinDuration

/**
 * 持股環＋加碼／減碼兩行。手機推新資料時由 [requestSurfaceUpdates] 叫來重畫；另外照 [tileRefreshAfter] 自己重拉
 * （盤中 15 分鐘，其他時間只在可能變成「手機沒有更新」的時點），手機斷線時提醒才出現得了。點 Tile 開手錶 App。
 */
class LadderTileService : Material3TileService() {
  override suspend fun MaterialScope.tileResponse(requestParams: TileRequest): Tile {
    val openApp = clickable(launchApp(this@LadderTileService), "open_app")
    val layout = when (val v = WatchBoard.read(this@LadderTileService)) {
      WatchView.Empty -> message(EMPTY_MESSAGE, openApp)
      WatchView.NeedsUpdate -> message(TOO_NEW_MESSAGE, openApp)
      is WatchView.Ready -> holdings(tileModel(v), openApp)
    }
    return tile(timeline = Timeline.fromLayoutElement(layout), freshness = tileRefreshAfter(Instant.now()).toKotlinDuration())
  }
}

private fun MaterialScope.message(body: String, onClick: Clickable): LayoutElement =
  primaryLayout(
    titleSlot = { text("0050 加減碼".layoutString) },
    mainSlot = { text(body.layoutString, typography = Typography.BODY_MEDIUM, maxLines = 3) },
    onClick = onClick,
  )

private fun MaterialScope.holdings(m: TileModel, onClick: Clickable): LayoutElement =
  primaryLayout(
    titleSlot = { text(m.header.layoutString, color = m.headerTone?.let(::toneColor) ?: colorScheme.onSurface, maxLines = 1) },
    mainSlot = {
      val colors = ProgressIndicatorColors(colorScheme.primary, colorScheme.surfaceContainer, colorScheme.primary)
      val ring = if (m.dashed) {
        segmentedCircularProgressIndicator(segmentCount = 12, staticProgress = m.weight, colors = colors, size = dp(RING_DP))
      } else {
        circularProgressIndicator(staticProgress = m.weight, colors = colors, size = dp(RING_DP))
      }
      column(
        box(ring, text(m.centerText.layoutString, typography = Typography.TITLE_MEDIUM, color = m.centerTone?.let(::toneColor) ?: colorScheme.onSurface), width = dp(RING_DP), height = dp(RING_DP)),
        spacer(height = dp(4f)),
        *listOfNotNull(
          m.pnlLine?.let { text(it.layoutString, typography = Typography.BODY_SMALL, color = m.pnlTone?.let(::toneColor) ?: colorScheme.onSurface, maxLines = 1) },
          m.weightLine?.let { text(it.layoutString, typography = Typography.BODY_SMALL, maxLines = 1) },
        ).toTypedArray(),
        text(m.addLine.layoutString, typography = Typography.BODY_SMALL, color = ADD, maxLines = 1),
        text(m.cutLine.layoutString, typography = Typography.BODY_SMALL, color = CUT, maxLines = 1),
        width = expand(),
        horizontalAlignment = LayoutElementBuilders.HORIZONTAL_ALIGN_CENTER,
      )
    },
    onClick = onClick,
  )

private fun toneColor(t: Tone): LayoutColor = when (t) {
  Tone.ADD -> ADD
  Tone.CUT -> CUT
  Tone.GUARD -> GUARD
}

private const val RING_DP = 64f
private val ADD: LayoutColor = WatchColors.ADD.argb
private val CUT: LayoutColor = WatchColors.CUT.argb
private val GUARD: LayoutColor = WatchColors.GUARD.argb

private fun launchApp(context: Context): ActionBuilders.LaunchAction =
  ActionBuilders.LaunchAction.Builder()
    .setAndroidActivity(
      ActionBuilders.AndroidActivity.Builder()
        .setPackageName(context.packageName)
        .setClassName(MainActivity::class.java.name)
        .build(),
    )
    .build()
