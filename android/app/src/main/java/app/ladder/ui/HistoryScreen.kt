package app.ladder.ui

import android.content.Context
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.ladder.Performance
import app.ladder.work.NotificationText
import java.time.LocalDate
import kotlin.math.abs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HistoryScreen(model: AppModel) {
  val rules by model.store.rules.collectAsStateWithLifecycle()
  val sim by model.store.sim.collectAsStateWithLifecycle()
  val opening by model.store.opening.collectAsStateWithLifecycle()
  val trades by model.store.trades.collectAsStateWithLifecycle()
  val moves by model.store.cashMoves.collectAsStateWithLifecycle()
  val snap by model.snapshot.collectAsStateWithLifecycle()
  var mine by rememberSaveable { mutableStateOf(false) }
  val bars = snap?.bars
  val result = remember(bars, rules, sim, opening, trades, moves, mine) {
    if (bars.isNullOrEmpty()) null else runCatching { if (mine) myHistory(bars, rules, opening, trades, moves) else simHistory(bars, rules, sim) }
  }
  val history = result?.getOrNull()
  val context = LocalContext.current
  val scope = rememberCoroutineScope()
  val snackbar = remember { SnackbarHostState() }
  val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/csv")) { uri ->
    val h = history ?: return@rememberLauncherForActivityResult
    if (uri != null) {
      scope.launch {
        val ok = withContext(Dispatchers.IO) { runCatching { writeText(context, uri, historyCsv(h.rows)) }.isSuccess }
        snackbar.showSnackbar(if (ok) "已匯出 ${h.rows.size} 筆" else "匯出失敗")
      }
    }
  }

  Scaffold(
    topBar = {
      TopAppBar(
        title = { Text("歷史") },
        actions = { TextButton(onClick = { export.launch(if (mine) "0050加減碼-我的成交.csv" else "0050加減碼-模擬.csv") }, enabled = history != null) { Text("匯出 CSV") } },
      )
    },
    snackbarHost = { SnackbarHost(snackbar) },
  ) { padding ->
    Box(Modifier.fillMaxSize().padding(top = padding.calculateTopPadding()), contentAlignment = Alignment.TopCenter) {
      LazyColumn(
        Modifier.widthIn(max = 720.dp).fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = padding.calculateBottomPadding() + 24.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        item {
          SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
            SegmentedButton(selected = !mine, onClick = { mine = false }, shape = SegmentedButtonDefaults.itemShape(0, 2), label = { Text("模擬帳戶") })
            SegmentedButton(selected = mine, onClick = { mine = true }, shape = SegmentedButtonDefaults.itemShape(1, 2), label = { Text("我的帳戶") })
          }
        }
        item {
          // 跟 Windows 版同一句：說清楚這條歷史是從哪天、用多少錢、用誰的紀錄算的。
          Note(
            if (mine) "從你的期初或第一筆紀錄起，用你記的成交；入金出金不算報酬（時間加權）" else "從 ${sim.startDate} 起、起始資金 ${Fmt.money(sim.capital)}，照目前的規則跑",
            Modifier.padding(horizontal = 4.dp),
          )
        }
        when {
          bars.isNullOrEmpty() -> item { Note("還沒有行情。到「下一步」按更新。", Modifier.padding(8.dp)) }
          result?.isFailure == true -> item { Note("算不出來：${result.exceptionOrNull()?.message}", Modifier.padding(8.dp)) }
          history == null -> item { Note("還沒有你的紀錄。到「帳戶」填期初持倉或記一筆成交，這裡就從那天起算。", Modifier.padding(8.dp)) }
          else -> {
            item { PerfCard(history.series, history.series.perf) }
            item { WeightChart(history.series) }
            item { Text("成交（${history.rows.size} 筆）", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(start = 4.dp, top = 8.dp)) }
            itemsIndexed(history.rows.asReversed()) { _, r -> HistoryRowCard(r) }
          }
        }
      }
    }
  }
}

private fun writeText(context: Context, uri: Uri, text: String) {
  context.contentResolver.openOutputStream(uri, "wt")!!.use { it.write(text.toByteArray(Charsets.UTF_8)) }
}

@Composable
private fun PerfCard(series: HistorySeries, perf: Performance?) {
  Card(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large, colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)) {
    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
      if (perf == null) {
        Text("帳戶有一天總資產 ≤ 0，算不出年化。", style = MaterialTheme.typography.bodyMedium)
      } else {
        Row(Modifier.fillMaxWidth()) {
          PerfCol("這套規則", perf.cagr, perf.maxDrawdown, Modifier.weight(1f))
          PerfCol("一直抱著", perf.holdCagr, perf.holdMaxDrawdown, Modifier.weight(1f))
        }
      }
      val years = perf?.years ?: (series.dates.size / 252.0)
      Text(
        "期間${Fmt.NB}${series.dates.first()}${Fmt.NB}～${Fmt.NB}${series.dates.last()}（${String.format(java.util.Locale.US, "%.1f", years)}${Fmt.NB}年）",
        style = MaterialTheme.typography.bodySmall.merge(Tnum),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
      )
      Note("照規則從起始日回放一次（看過全期資料）。不偷看未來的驗證：每年比一直抱著少 6～8 點，見〈關於〉。")
    }
  }
}

/** 兩欄用同一種字級與內文色：這裡是回放，不是在說哪一邊賺、哪一邊賠，所以不套漲跌紅綠、也不放大規則那一欄。 */
@Composable
private fun PerfCol(title: String, cagr: Double, mdd: Double, modifier: Modifier) {
  Column(modifier) {
    Text(title, style = MaterialTheme.typography.labelLarge)
    Text("年化${Fmt.NB}${Fmt.pct(cagr, sign = true)}", style = MaterialTheme.typography.titleMedium.merge(Tnum))
    Text("最大回撤${Fmt.NB}${Fmt.pct(mdd, sign = true)}", style = MaterialTheme.typography.bodyMedium.merge(Tnum), color = MaterialTheme.colorScheme.onSurfaceVariant)
  }
}

/**
 * 橘線＝持股 %，格線 100／50／0%；灰線＝0050 價格，縮在 0～30% 之間（畫在 0% 格線下面會像負值）；保護中的區段背景淡紫；
 * 底下是年份軸。點數比畫面寬時抽樣，不改形狀。
 */
@Composable
private fun WeightChart(series: HistorySeries) {
  val line = Market.colors.line
  val guardBg = Market.colors.guardContainer
  val priceColor = MaterialTheme.colorScheme.outline
  val grid = MaterialTheme.colorScheme.outlineVariant
  val axisStyle = MaterialTheme.typography.labelSmall.copy(color = MaterialTheme.colorScheme.onSurfaceVariant)
  val measurer = rememberTextMeasurer()
  val last = series.weight.lastOrNull() ?: 0.0
  val ticks = remember(series) { yearTicks(series.dates) }
  Card(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large, colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)) {
    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
      Text("持股 % 走勢（現在${Fmt.NB}${Fmt.pct(last)}）", style = MaterialTheme.typography.titleSmall)
      Canvas(Modifier.fillMaxWidth().height(220.dp).semantics { contentDescription = "持股比例走勢圖，現在 ${Fmt.pct(last)}" }) {
        val n = series.weight.size
        if (n < 2) return@Canvas
        val w = size.width
        val top = 4.dp.toPx()
        val plotH = size.height - top - 22.dp.toPx()
        val x = { i: Int -> i.toFloat() / (n - 1) * w }
        val y = { frac: Float -> top + plotH * (1 - frac) }
        var i = 0
        while (i < n) {
          if (series.guard[i]) {
            var j = i
            while (j + 1 < n && series.guard[j + 1]) j++
            drawRect(guardBg, topLeft = Offset(x(i), top), size = Size((x(j) - x(i)).coerceAtLeast(1f), plotH))
            i = j + 1
          } else {
            i++
          }
        }
        for (g in listOf(0f, 0.5f, 1f)) drawLine(grid, Offset(0f, y(g)), Offset(w, y(g)), strokeWidth = 1f)
        val stepN = maxOf(1, n / w.toInt().coerceAtLeast(1))
        val lo = series.price.minOrNull() ?: 0.0
        val hi = series.price.maxOrNull() ?: 1.0
        val price = Path()
        val weight = Path()
        var k = 0
        while (k < n) {
          val px = x(k)
          val py = y(0.30f * ((series.price[k] - lo) / (hi - lo).coerceAtLeast(1e-9)).toFloat())
          val wy = y(series.weight[k].coerceIn(0.0, 1.0).toFloat())
          if (k == 0) {
            price.moveTo(px, py)
            weight.moveTo(px, wy)
          } else {
            price.lineTo(px, py)
            weight.lineTo(px, wy)
          }
          k = if (k + stepN >= n && k != n - 1) n - 1 else k + stepN
        }
        drawPath(price, priceColor.copy(alpha = 0.6f), style = Stroke(width = 1.5.dp.toPx()))
        drawPath(weight, line, style = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
        for ((idx, label) in ticks) {
          val tx = x(idx)
          drawLine(grid, Offset(tx, y(0f)), Offset(tx, y(0f) + 4.dp.toPx()), strokeWidth = 1f)
          val m = measurer.measure(label, axisStyle)
          drawText(m, topLeft = Offset((tx - m.size.width / 2f).coerceIn(0f, w - m.size.width), y(0f) + 6.dp.toPx()))
        }
      }
      androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        Note("橘線＝持股 %（格線 100／50／0%）")
        Note("灰線＝0050 價格（縮小畫在底部）")
        Note("淡紫底＝保護中")
      }
    }
  }
}

/** 年份軸的刻度：每年第一個交易日的位置，年份數用 1／2／5／10 年一格，讓標籤不超過 6 個左右。 */
internal fun yearTicks(dates: List<String>): List<Pair<Int, String>> {
  if (dates.size < 2) return emptyList()
  val first = dates.first().take(4).toInt()
  val span = dates.last().take(4).toInt() - first + 1
  val step = when {
    span <= 6 -> 1
    span <= 12 -> 2
    span <= 30 -> 5
    else -> 10
  }
  val out = ArrayList<Pair<Int, String>>()
  var prev = ""
  for ((i, d) in dates.withIndex()) {
    val y = d.take(4)
    if (y == prev) continue
    prev = y
    if (y.toInt() % step == 0) out += i to y
  }
  return out
}

@Composable
private fun HistoryRowCard(r: HistoryRow) {
  var open by remember { mutableStateOf(false) }
  val accent = if (r.buy) Market.colors.add else Market.colors.cut
  Card(
    Modifier.fillMaxWidth().clickable { open = !open },
    shape = MaterialTheme.shapes.large,
    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
  ) {
    Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
      Row(verticalAlignment = Alignment.CenterVertically) {
        // 只有「類型」上色：日期是資料，不是買賣方向。
        Text(
          buildAnnotatedString {
            append(r.date)
            append("　")
            withStyle(SpanStyle(color = accent)) { append(r.label) }
          },
          style = MaterialTheme.typography.bodyLarge.merge(Tnum),
          modifier = Modifier.weight(1f),
        )
        Text("${if (r.buy) "買" else "賣"} ${Fmt.sh(Math.rint(abs(r.shares)))}", style = MaterialTheme.typography.bodyLarge.merge(Tnum))
      }
      val sig = if (r.signalClose > 0) "訊號收盤${Fmt.NB}${Fmt.price(r.signalClose)}　" else ""
      val fill = if (r.fillPrice > 0) "成交${Fmt.NB}${Fmt.price(r.fillPrice)}" else "${NotificationText.nextOpen(LocalDate.parse(r.date))}成交"
      Text("$sig$fill　${NotificationText.weights(r.weightBefore, r.weightAfter)}", style = MaterialTheme.typography.bodySmall.merge(Tnum), color = MaterialTheme.colorScheme.onSurfaceVariant)
      if (open) {
        Text(
          "這次${if (r.buy) "買" else "賣"}了總資產的${Fmt.NB}${String.format(java.util.Locale.US, "%.1f%%", r.shareOfEquity * 100)}，金額${Fmt.NB}${Fmt.money(r.amount)}${Fmt.NB}元",
          style = MaterialTheme.typography.bodyMedium.merge(Tnum),
          modifier = Modifier.padding(top = 4.dp),
        )
      }
    }
  }
}
