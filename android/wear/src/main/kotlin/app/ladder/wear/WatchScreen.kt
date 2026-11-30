package app.ladder.wear

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.wear.compose.foundation.lazy.TransformingLazyColumn
import androidx.wear.compose.foundation.lazy.TransformingLazyColumnItemScope
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import androidx.wear.compose.material3.AppScaffold
import androidx.wear.compose.material3.Card
import androidx.wear.compose.material3.CardDefaults
import androidx.wear.compose.material3.EdgeButton
import androidx.wear.compose.material3.EdgeButtonSize
import androidx.wear.compose.material3.LocalContentColor
import androidx.wear.compose.material3.FilledTonalButton
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.SurfaceTransformation
import androidx.wear.compose.material3.Text
import androidx.wear.compose.material3.lazy.TransformationSpec
import androidx.wear.compose.material3.lazy.rememberTransformationSpec
import androidx.wear.compose.material3.lazy.transformedHeight
import app.ladder.watchlink.Due
import app.ladder.watchlink.Entry
import app.ladder.watchlink.GuardLine
import app.ladder.watchlink.Level
import app.ladder.watchlink.Tone
import app.ladder.watchlink.WatchSummary

/** 手錶 App 的整個畫面；[view] 是 null 表示還在讀 Data Layer。點任何卡片或底部按鈕都是「在手機上開啟」。 */
@Composable
fun WatchApp(view: WatchView?, onOpenPhone: () -> Unit) {
  AppScaffold {
    when (view) {
      null -> MessageScreen("讀取中…", null)
      WatchView.Empty -> MessageScreen(EMPTY_MESSAGE, onOpenPhone)
      WatchView.NeedsUpdate -> MessageScreen(TOO_NEW_MESSAGE, null)
      is WatchView.Ready -> SummaryScreen(view, onOpenPhone)
    }
  }
}

@Composable
private fun OpenOnPhoneButton(onOpenPhone: () -> Unit) {
  EdgeButton(onClick = onOpenPhone, buttonSize = EdgeButtonSize.Large) { Text("在手機上開啟", maxLines = 1) }
}

@Composable
private fun MessageScreen(message: String, onOpenPhone: (() -> Unit)?) {
  ScreenScaffold { padding ->
    Column(
      Modifier.fillMaxSize().padding(padding).padding(horizontal = 16.dp),
      horizontalAlignment = Alignment.CenterHorizontally,
      verticalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterVertically),
    ) {
      Text(message, style = MaterialTheme.typography.bodyLarge, textAlign = TextAlign.Center)
      if (onOpenPhone != null) FilledTonalButton(onClick = onOpenPhone, label = { Text("在手機上開啟") })
    }
  }
}

@Composable
private fun SummaryScreen(view: WatchView.Ready, onOpenPhone: () -> Unit) {
  val s = view.summary
  val state = rememberTransformingLazyColumnState()
  val spec = rememberTransformationSpec()
  ScreenScaffold(scrollState = state, edgeButton = { OpenOnPhoneButton(onOpenPhone) }) { padding ->
    TransformingLazyColumn(state = state, contentPadding = padding, verticalArrangement = Arrangement.spacedBy(6.dp)) {
      item { PriceBlock(s) }
      s.due?.let { d -> item { DueCard(d, spec, onOpenPhone) } }
      item { RingBlock(s) }
      s.entry?.let { e -> item { EntryCard(e, spec, onOpenPhone) } }
      item { LevelCard(s.add, Tone.ADD, s.live?.closing == true, spec, onOpenPhone) }
      item { LevelCard(s.cut, Tone.CUT, s.live?.closing == true, spec, onOpenPhone) }
      s.guard?.let { g -> item { GuardCard(g, spec, onOpenPhone) } }
      item { Footer(view) }
    }
  }
}

@Composable
private fun PriceBlock(s: WatchSummary) {
  Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
    Text("0050　${s.closeText}", style = MaterialTheme.typography.titleLarge.merge(Tnum), fontWeight = FontWeight.Bold)
    Text(s.asOfText, style = MaterialTheme.typography.labelMedium.merge(Tnum), color = MaterialTheme.colorScheme.onSurfaceVariant)
    s.live?.let { Text(it.text, style = MaterialTheme.typography.labelMedium.merge(Tnum), textAlign = TextAlign.Center) }
  }
}

@Composable
private fun RingBlock(s: WatchSummary) {
  val h = s.holdings
  val guardActive = s.guard?.active == true
  Column(Modifier.fillMaxWidth().padding(vertical = 4.dp), horizontalAlignment = Alignment.CenterHorizontally) {
    val pct = h.pnlPctText
    // 環的弧線一律是持股；有未實現損益 % 時中央大字放它、持股 % 改到環下那行（使用者 2026-11-30：「字對調 圓圈不動 圓圈是+-?% 未實現損益」）。
    Ring(
      h.weight, pct ?: h.weightText, dashed = h.isEntryPlan, guard = guardActive, halo = s.due?.tone?.let(WatchColors::tone),
      labelColor = if (pct != null) pnlColor(h.pnl) else Color.Unspecified,
      description = pct?.let { "未實現損益 $it，股票 ${h.weightText}" } ?: "股票 ${h.weightText}",
    )
    if (pct != null) Text("持股$NB${h.weightText}", style = MaterialTheme.typography.labelMedium.merge(Tnum))
    Text(h.basisShort, style = MaterialTheme.typography.labelSmall.merge(Tnum), color = MaterialTheme.colorScheme.onSurfaceVariant)
    Text("總資產$NB${h.equityText}", style = MaterialTheme.typography.labelMedium.merge(Tnum))
    if (pct == null) h.pnlText?.let { Text(it, style = MaterialTheme.typography.labelMedium.merge(Tnum), color = pnlColor(h.pnl)) }
    if (h.isEntryPlan) Text("今天進場試算", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
  }
}

/** 手機的持股環縮小版：實線段＝股票、空段＝預備金；虛線＝進場試算；保護中淡紫；到價那天外面多一圈方向色。 */
@Composable
private fun Ring(
  weight: Double,
  label: String,
  dashed: Boolean,
  guard: Boolean,
  halo: Color?,
  size: Dp = 84.dp,
  labelColor: Color = Color.Unspecified,
  description: String = "股票 $label",
) {
  val track = MaterialTheme.colorScheme.secondaryContainer
  val fill = if (guard) Color(WatchColors.GUARD) else MaterialTheme.colorScheme.primary
  val sweep = weight.coerceIn(0.0, 1.0).toFloat() * 360f
  Box(Modifier.size(size).semantics { contentDescription = description }, contentAlignment = Alignment.Center) {
    Canvas(Modifier.size(size)) {
      val stroke = this.size.minDimension * 0.1f
      val inset = stroke / 2 + (if (halo != null) stroke * 0.9f else 0f)
      val arc = Size(this.size.width - inset * 2, this.size.height - inset * 2)
      val tl = Offset(inset, inset)
      if (halo != null) drawCircle(halo, radius = this.size.minDimension / 2 - stroke * 0.25f, style = Stroke(stroke * 0.35f))
      val effect = if (dashed) PathEffect.dashPathEffect(floatArrayOf(stroke * 0.9f, stroke * 0.6f)) else null
      drawArc(track, 0f, 360f, false, tl, arc, style = Stroke(stroke, pathEffect = effect))
      if (sweep > 0f) drawArc(fill, -90f, sweep, false, tl, arc, style = Stroke(stroke, cap = StrokeCap.Round, pathEffect = effect))
    }
    Text(label, style = MaterialTheme.typography.titleLarge.merge(Tnum), fontWeight = FontWeight.Bold, color = labelColor)
  }
}

@Composable
private fun TransformingLazyColumnItemScope.WatchCard(
  spec: TransformationSpec,
  onClick: () -> Unit,
  container: Color = MaterialTheme.colorScheme.surfaceContainer,
  content: Color = MaterialTheme.colorScheme.onSurface,
  body: @Composable () -> Unit,
) {
  Card(
    onClick = onClick,
    modifier = Modifier.fillMaxWidth().transformedHeight(this, spec),
    colors = CardDefaults.cardColors(containerColor = container, contentColor = content),
    transformation = SurfaceTransformation(spec),
  ) {
    // 卡片的 contentColor 沒傳到內文（截圖裡到價橫幅的字是淺色），這裡明確給。
    CompositionLocalProvider(LocalContentColor provides content) { body() }
  }
}

@Composable
private fun TransformingLazyColumnItemScope.DueCard(d: Due, spec: TransformationSpec, onClick: () -> Unit) {
  WatchCard(spec, onClick, container = WatchColors.tone(d.tone), content = WatchColors.onTone(d.tone)) {
    Text(d.title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
    Text(d.actionText, style = MaterialTheme.typography.bodyMedium.merge(Tnum))
    Text(d.weightText, style = MaterialTheme.typography.labelSmall.merge(Tnum))
  }
}

@Composable
private fun TransformingLazyColumnItemScope.EntryCard(e: Entry, spec: TransformationSpec, onClick: () -> Unit) {
  WatchCard(spec, onClick, container = MaterialTheme.colorScheme.primaryContainer, content = MaterialTheme.colorScheme.onPrimaryContainer) {
    Text(e.title, style = MaterialTheme.typography.titleSmall.merge(Tnum), fontWeight = FontWeight.Bold)
    Text(e.actionText, style = MaterialTheme.typography.bodySmall.merge(Tnum))
  }
}

@Composable
private fun TransformingLazyColumnItemScope.LevelCard(l: Level, tone: Tone, closing: Boolean, spec: TransformationSpec, onClick: () -> Unit) {
  val accent = WatchColors.tone(tone)
  WatchCard(spec, onClick) {
    Text(l.title, style = MaterialTheme.typography.labelMedium, color = if (l.blocked) accent.copy(alpha = 0.6f) else accent)
    Text(l.boundText, style = MaterialTheme.typography.titleLarge.merge(Tnum), fontWeight = FontWeight.Bold)
    Text("距收盤$NB${l.distCloseText}", style = MaterialTheme.typography.bodySmall.merge(Tnum), color = MaterialTheme.colorScheme.onSurfaceVariant)
    l.distLiveText?.let { Text("${if (closing) "距今天收盤" else "距盤中價"}$NB$it", style = MaterialTheme.typography.bodySmall.merge(Tnum), color = MaterialTheme.colorScheme.onSurfaceVariant) }
    Text(l.actionText, style = MaterialTheme.typography.bodyMedium.merge(Tnum))
    l.weightText?.let { Text(it, style = MaterialTheme.typography.labelSmall.merge(Tnum), color = MaterialTheme.colorScheme.onSurfaceVariant) }
  }
}

@Composable
private fun TransformingLazyColumnItemScope.GuardCard(g: GuardLine, spec: TransformationSpec, onClick: () -> Unit) {
  if (g.active) {
    WatchCard(spec, onClick, container = Color(WatchColors.GUARD_CONTAINER), content = Color(WatchColors.GUARD)) {
      Text(g.text, style = MaterialTheme.typography.bodySmall)
    }
  } else {
    WatchCard(spec, onClick) { Text(g.text, style = MaterialTheme.typography.bodySmall) }
  }
}

@Composable
private fun Footer(view: WatchView.Ready) {
  Text(
    view.footer,
    modifier = Modifier.fillMaxWidth().padding(top = 2.dp),
    style = MaterialTheme.typography.labelSmall.merge(Tnum),
    color = if (view.stale) Color(WatchColors.WARN) else MaterialTheme.colorScheme.onSurfaceVariant,
    textAlign = TextAlign.Center,
  )
}

/** 台股慣例：賺紅、賠綠（同手機 pnlColor）。 */
@Composable
private fun pnlColor(x: Double?): Color = when {
  x == null || kotlin.math.abs(x) < 0.5 -> MaterialTheme.colorScheme.onSurface
  x > 0 -> Color(WatchColors.ADD)
  else -> Color(WatchColors.CUT)
}
