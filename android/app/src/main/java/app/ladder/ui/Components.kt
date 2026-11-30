package app.ladder.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.ladder.Action
import app.ladder.Fill
import app.ladder.GuardStatus
import app.ladder.NextStep
import app.ladder.work.NotificationText
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToLong

/** 數字一律等寬，對齊與跳動都比較穩。 */
private val TabularNums = TextStyle(fontFeatureSettings = "tnum")

object Fmt {
  fun price(x: Double): String = String.format(Locale.TAIWAN, "%.2f", x)
  fun pct(x: Double, sign: Boolean = false): String {
    val v = x * 100
    val s = String.format(Locale.TAIWAN, "%.1f%%", abs(v))
    return when {
      !sign -> String.format(Locale.TAIWAN, "%.0f%%", v)
      v > 0.0499 -> "+$s"
      v < -0.0499 -> "−$s"
      else -> s
    }
  }
  fun shares(x: Long): String = String.format(Locale.TAIWAN, "%,d", x)
  fun money(x: Double): String = String.format(Locale.TAIWAN, "%,d", x.roundToLong())
  /** 正數帶 +、負數用數學減號 −（跟 % 的寫法一致）。 */
  fun signedMoney(x: Double): String {
    val r = x.roundToLong()
    return when {
      r > 0 -> "+${money(x)}"
      r < 0 -> "−${money(-x)}"
      else -> "0"
    }
  }
  /** 股數可以有零股以外的小數（模擬或手填）：整數照千分位，否則最多兩位小數。 */
  fun qty(x: Double): String =
    if (abs(x - Math.rint(x)) < 1e-9) shares(Math.rint(x).toLong()) else String.format(Locale.TAIWAN, "%,.2f", x).trimEnd('0').trimEnd('.')
  /** 「5.5 萬」這種口語金額，一萬以下照實寫；數字與單位之間用不換行空格，折行不會把「萬」單獨推到下一行。 */
  fun wan(x: Double): String = if (abs(x) >= 10_000) String.format(Locale.TAIWAN, "%.1f%s萬", x / 10_000, NB) else money(x)
  /** 帶正負號的「萬」：+1.2 萬、−3,456。 */
  fun signedWan(x: Double): String = when {
    x.roundToLong() > 0 -> "+${wan(x)}"
    x.roundToLong() < 0 -> "−${wan(-x)}"
    else -> "0"
  }
  const val NB = NotificationText.NB
  private val KEEP = Regex("下個交易日|開盤|週[一二三四五六日]|預備金|加碼價|減碼價|其餘|手續費|上次更新|下次|成交價|參考價|總資產|持股|入金|收盤|會先問你|驗證")
  /**
   * 中文沒有空格，折行會從詞中間切開（「加／碼價」「預備／金」）。這幾個固定詞的字與字之間放 U+2060（零寬、不可斷），整個詞就不會被拆；
   * 只用在畫面的字串，通知與備份不用。
   */
  fun keep(s: String): String = KEEP.replace(s) { m -> m.value.toList().joinToString("\u2060") }.replace(" %", "\u00A0%")
  /** 「721 股」，數字與單位黏在一起。 */
  fun sh(x: Long): String = NotificationText.sharesText(x)
  fun sh(x: Double): String = qty(x) + NB + "股"
  /** 括號金額：顯示的股數×價格，寫成「（約 2.6 萬）」。 */
  fun about(shares: Double, price: Double): String = "（約$NB${wan(shares * price)}）"
}

/**
 * 簽名造型：持股比例環。實線段＝股票、空段＝預備金；[dashed]＝模擬帳戶（還沒填真實帳戶）；
 * [guard]＝保護中（環改淡紫）；[dueColor]＝今天到價時環外再一圈，用方向色（加碼紅、減碼綠、保護淡紫），沒到價是 null。
 */
@Composable
fun PositionRing(weight: Double, modifier: Modifier = Modifier, size: Dp = 168.dp, dashed: Boolean = false, guard: Boolean = false, dueColor: Color? = null) {
  val track = MaterialTheme.colorScheme.secondaryContainer
  val fill = if (guard) Market.colors.guard else MaterialTheme.colorScheme.primary
  val halo = dueColor ?: Color.Unspecified
  val due = dueColor != null
  val label = "股票 ${Fmt.pct(weight)}，預備金 ${Fmt.pct(1 - weight)}"
  // 盤中價每 60 秒換一次：環平滑過渡，不跳。
  val shown by animateFloatAsState(weight.coerceIn(0.0, 1.0).toFloat(), animationSpec = tween(400), label = "ring")
  Box(modifier.size(size).semantics { contentDescription = label }, contentAlignment = Alignment.Center) {
    Canvas(Modifier.size(size)) {
      val stroke = this.size.minDimension * 0.09f
      val inset = stroke / 2 + (if (due) stroke * 0.9f else 0f)
      val arc = Size(this.size.width - inset * 2, this.size.height - inset * 2)
      val tl = Offset(inset, inset)
      if (due) {
        drawCircle(halo, radius = this.size.minDimension / 2 - stroke * 0.25f, style = Stroke(stroke * 0.35f))
      }
      val effect = if (dashed) PathEffect.dashPathEffect(floatArrayOf(stroke * 0.9f, stroke * 0.6f)) else null
      drawArc(track, 0f, 360f, false, tl, arc, style = Stroke(stroke, pathEffect = effect))
      val sweep = shown * 360f
      if (sweep > 0f) drawArc(fill, -90f, sweep, false, tl, arc, style = Stroke(stroke, cap = StrokeCap.Round, pathEffect = effect))
    }
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
      Text(Fmt.pct(weight), style = MaterialTheme.typography.displaySmall.merge(TabularNums), fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onSurface)
      Text("股票", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
  }
}

/** 到價外環的顏色：加碼紅、減碼綠、保護類淡紫；沒到價是 null。 */
@Composable
fun dueRingColor(due: Fill?): Color? = when (due?.action) {
  Action.ADD, Action.CONTRIB_BUY -> Market.colors.add
  Action.CUT -> Market.colors.cut
  Action.DERISK, Action.RESTORE -> Market.colors.guard
  else -> null
}

enum class LevelKind { ADD, CUT }

/** 下次加碼／減碼卡：價位大字、到價要做什麼、持股前後。加碼紅、減碼綠（台股配色）。 */
@Composable
fun LevelCard(kind: LevelKind, step: NextStep, modifier: Modifier = Modifier, blocked: Boolean = false, afterFill: Boolean = false) {
  val m = Market.colors
  val accent = if (kind == LevelKind.ADD) m.add else m.cut
  val price = if (kind == LevelKind.ADD) step.addPrice else step.cutPrice
  val dist = price / step.close - 1
  val shares = if (kind == LevelKind.ADD) step.addShares else step.cutShares
  val after = if (kind == LevelKind.ADD) step.weightAfterAdd else step.weightAfterCut
  val title = (if (afterFill) "成交後的" else "") + (if (kind == LevelKind.ADD) "下次加碼" else "下次減碼")
  // 不用「≤ ≥」：這兩個符號在部分字型的備援字型裡比數字小、位置偏低；「以下／以上」本來就含邊界，意思一樣。
  val bound = if (kind == LevelKind.ADD) "以下" else "以上"
  val verb = if (kind == LevelKind.ADD) "買" else "賣"
  val nb = Fmt.NB
  Card(
    modifier.fillMaxWidth(),
    shape = MaterialTheme.shapes.large,
    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
  ) {
    Row(Modifier.padding(16.dp), verticalAlignment = Alignment.Top) {
      Box(Modifier.width(4.dp).height(64.dp)) {
        Canvas(Modifier.size(4.dp, 64.dp)) { drawRoundRect(if (blocked) accent.copy(alpha = 0.35f) else accent, cornerRadius = androidx.compose.ui.geometry.CornerRadius(4f, 4f)) }
      }
      Spacer(Modifier.width(12.dp))
      Column(Modifier.weight(1f)) {
        Text(title, style = MaterialTheme.typography.titleSmall, color = accent)
        Text(
          "收盤$nb${Fmt.price(price)}$nb$bound",
          style = MaterialTheme.typography.titleLarge.merge(TabularNums),
          fontWeight = FontWeight.Bold,
        )
        Text("距收盤$nb${Fmt.pct(dist, sign = true)}", style = MaterialTheme.typography.bodyMedium.merge(TabularNums), color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (blocked) {
          Text("保護中：到價也不買", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        } else if (shares <= 0) {
          Text(if (kind == LevelKind.ADD) "預備金不夠買 1 股" else "沒有股票可賣", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        } else {
          // 還沒到價，所以不寫日期：成交日是到價那天的下一個交易日，今天寫死會寫錯。
          Text(Fmt.keep("→ 到價後，下個交易日開盤$verb ${Fmt.sh(shares)}${Fmt.about(shares.toDouble(), price)}"), style = MaterialTheme.typography.bodyLarge.merge(TabularNums))
          Text(Fmt.keep(NotificationText.weights(step.weightNow, after)), style = MaterialTheme.typography.bodyMedium.merge(TabularNums), color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
      }
    }
  }
}

/** 今天收盤已到價：明天開盤要做什麼，加一顆「我買了／我賣了」去記成交。 */
@Composable
fun DueBanner(step: NextStep, onRecord: () -> Unit, modifier: Modifier = Modifier) {
  val due = step.due ?: return
  val buy = due.amount > 0
  val m = Market.colors
  val bg = if (buy) m.add else m.cut
  val fg = if (buy) m.onAdd else m.onCut
  // 到價那天要照今天收盤算的股數（跟通知同一個數），不是 addShares：那是照加碼價估的。括號金額＝股數×今天收盤。
  val shares = abs(due.sharesDelta).roundToLong()
  val open = NotificationText.nextOpen(java.time.LocalDate.parse(step.asOf))
  val title = when (due.action) {
    Action.DERISK -> "今天保護觸發"
    Action.RESTORE -> "今天保護解除"
    else -> if (buy) "今天到加碼價！" else "今天到減碼價！"
  }
  Card(modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large, colors = CardDefaults.cardColors(containerColor = bg, contentColor = fg)) {
    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
      Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
      Text(
        Fmt.keep("$open${if (buy) "買" else "賣"} ${Fmt.sh(shares)}${Fmt.about(shares.toDouble(), step.close)}"),
        style = MaterialTheme.typography.bodyLarge.merge(TabularNums),
      )
      Text(Fmt.keep(NotificationText.weights(due.weightBefore, due.weightAfter)), style = MaterialTheme.typography.bodyMedium.merge(TabularNums))
      Button(onRecord, colors = ButtonDefaults.buttonColors(containerColor = fg, contentColor = bg)) {
        Text(if (buy) "我買了，記一筆" else "我賣了，記一筆")
      }
    }
  }
}

/** 保護狀態卡；保護設成「不保護」時不顯示（由呼叫端決定）。 */
@Composable
fun GuardCard(guard: GuardStatus, modifier: Modifier = Modifier) {
  val m = Market.colors
  Card(
    modifier.fillMaxWidth(),
    shape = MaterialTheme.shapes.large,
    colors = CardDefaults.cardColors(containerColor = if (guard.active) m.guardContainer else MaterialTheme.colorScheme.surfaceContainerLow),
  ) {
    Column(Modifier.padding(16.dp)) {
      Text(guard.detail, style = MaterialTheme.typography.titleSmall, color = if (guard.active) m.guard else MaterialTheme.colorScheme.onSurface)
      val sma = guard.sma200
      if (sma != null) {
        val trend = when (guard.sma200Rising) {
          true -> "比 20 天前高"
          false -> "比 20 天前低"
          null -> ""
        }
        Text("SMA200 ${Fmt.price(sma)}，$trend", style = MaterialTheme.typography.bodyMedium.merge(TabularNums), color = MaterialTheme.colorScheme.onSurfaceVariant)
      }
    }
  }
}

/** 一行「標籤……數值」，帳戶與持倉卡用。 */
@Composable
fun StatRow(label: String, value: String, modifier: Modifier = Modifier, valueColor: Color = Color.Unspecified) {
  Row(modifier.fillMaxWidth().padding(vertical = 4.dp), horizontalArrangement = Arrangement.SpaceBetween) {
    Text(label, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    Text(value, style = MaterialTheme.typography.bodyLarge.merge(TabularNums), color = valueColor)
  }
}

/** 漲跌色：正紅負綠（台股）。 */
@Composable
fun pnlColor(x: Double): Color = when {
  x > 0 -> Market.colors.add
  x < 0 -> Market.colors.cut
  else -> MaterialTheme.colorScheme.onSurface
}
