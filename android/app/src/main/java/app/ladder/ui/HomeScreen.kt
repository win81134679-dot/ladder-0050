package app.ladder.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.ladder.Action
import app.ladder.EntryPlan
import app.ladder.NextStep
import app.ladder.Opening
import app.ladder.Guard
import app.ladder.PendingBuy
import app.ladder.R
import app.ladder.Side
import app.ladder.TradeKind
import app.ladder.data.MarketSnapshot
import app.ladder.engine.Marked
import app.ladder.engine.Valuation
import app.ladder.engine.mark
import app.ladder.engine.valuationPrice
import app.ladder.quote.IntradayQuote
import app.ladder.quote.QuoteKind
import app.ladder.quote.QuoteSource
import app.ladder.work.NotificationText
import java.time.Instant
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import kotlin.math.abs
import kotlin.math.roundToLong

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(model: AppModel, onRecord: (TradeDraft) -> Unit, onOpenSettings: () -> Unit, onOpenAccount: () -> Unit) {
  val settings by model.store.settings.collectAsStateWithLifecycle()
  val rules by model.store.rules.collectAsStateWithLifecycle()
  val sim by model.store.sim.collectAsStateWithLifecycle()
  val opening by model.store.opening.collectAsStateWithLifecycle()
  val trades by model.store.trades.collectAsStateWithLifecycle()
  val moves by model.store.cashMoves.collectAsStateWithLifecycle()
  val pending by model.store.pendingBuys.collectAsStateWithLifecycle()
  val snap by model.snapshot.collectAsStateWithLifecycle()
  val loaded by model.loaded.collectAsStateWithLifecycle()
  val refresh by model.refreshState.collectAsStateWithLifecycle()
  val quote by model.quote.collectAsStateWithLifecycle()
  LaunchedEffect(Unit) { model.refreshQuote() }

  Scaffold(topBar = { TopAppBar(title = { Text("下一步") }) }) { padding ->
    Box(Modifier.fillMaxSize().padding(top = padding.calculateTopPadding()), contentAlignment = Alignment.TopCenter) {
      Column(
        Modifier.widthIn(max = 720.dp).fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp).padding(bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
      ) {
        val bars = snap?.bars
        when {
          settings.finlabToken.isBlank() -> EmptyCard("先到設定填 FinLab token", "App 每天從 FinLab 抓 0050 的收盤，用來算下一個加碼價、減碼價。", "去設定", onOpenSettings)
          bars.isNullOrEmpty() -> if (loaded) {
            EmptyCard(
              "還沒有資料",
              (refresh as? RefreshState.Failed)?.message ?: "按「立即更新」從 FinLab 抓 0050（約 2 秒、0.6 MB）。",
              if (refresh == RefreshState.Running) "FinLab 更新中…" else "立即更新",
            ) { model.refresh() }
          }
          else -> {
            val result = remember(bars, rules, sim, opening, trades, moves) { runCatching { plan(bars, rules, sim, opening, trades, moves) } }
            val p = result.getOrNull()
            if (p == null) {
              EmptyCard("算不出下一步", result.exceptionOrNull()?.message ?: "", "去設定", onOpenSettings)
            } else {
              PriceCard(model, p, snap!!, refresh, quote)
              val due = p.step.due
              if (due != null) {
                DueBanner(p.step, onRecord = {
                  val side = if (due.amount > 0) Side.BUY else Side.SELL
                  onRecord(TradeDraft(Texts.tradeKindFor(due.action), side, abs(due.sharesDelta).roundToLong()))
                })
              }
              val today = model.clock().atZone(IntradayQuote.TAIPEI).toLocalDate()
              pending.forEach { b -> PendingBanner(b, today) { onRecord(TradeDraft(TradeKind.CONTRIB_BUY, Side.BUY, b.shares.roundToLong(), b.id)) } }
              val valuation = valuationPrice(quote.quote, snap!!.bars.last(), model.clock())
              RingBlock(p, valuation, onOpenAccount)
              p.step.entry?.let { e ->
                EntryCard(p.step, e) {
                  onRecord(TradeDraft(TradeKind.CONTRIB_BUY, Side.BUY, e.shares, openingOnSave = Opening(p.step.asOf, 0.0, 0.0, e.invest, 0.0)))
                }
              }
              // 到價那天卡片改顯示「這筆成交之後」的下一步（參考價換成今天收盤），不然會叫人用舊價位再做一次。
              val levels = p.step.afterDue ?: p.step
              val afterFill = p.step.afterDue != null
              LevelCard(LevelKind.ADD, levels, Modifier.testTag("level-add"), blocked = levels.guard.active, afterFill = afterFill)
              LevelCard(LevelKind.CUT, levels, Modifier.testTag("level-cut"), afterFill = afterFill)
              if (rules.guard != Guard.NONE) {
                GuardCard(p.step.guard.copy(detail = Texts.guardHeadline(rules.guard, p.step.guard.active, rules.floorWeight)))
              }
              DataRow(model, snap!!)
            }
          }
        }
      }
    }
  }
}

@Composable
private fun EmptyCard(title: String, body: String, button: String, onClick: () -> Unit) {
  Card(Modifier.fillMaxWidth().padding(top = 8.dp), shape = MaterialTheme.shapes.large, colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)) {
    Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
      Text(title, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
      if (body.isNotEmpty()) Text(Fmt.keep(body), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
      Button(onClick = onClick) { Text(button) }
    }
  }
}

private val MD: DateTimeFormatter = DateTimeFormatter.ofPattern("MM-dd")
private val HM: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")

private fun shortDate(iso: String): String = runCatching { LocalDate.parse(iso).format(MD) }.getOrDefault(iso)

@Composable
private fun PriceCard(model: AppModel, p: Plan, snap: MarketSnapshot, refresh: RefreshState, quote: QuoteState) {
  val step = p.step
  val today = model.clock().atZone(IntradayQuote.TAIPEI).toLocalDate()
  val isToday = step.asOf == today.toString()
  Card(Modifier.fillMaxWidth().padding(top = 4.dp), shape = MaterialTheme.shapes.large, colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)) {
    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
      Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
          Text("0050　${Fmt.price(step.close)}", style = MaterialTheme.typography.headlineMedium.merge(Tnum), fontWeight = FontWeight.Bold)
          Text(
            if (isToday) "${step.asOf} 收盤" else "資料到 ${shortDate(step.asOf)}",
            style = MaterialTheme.typography.bodyMedium.merge(Tnum),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
        }
        FilledTonalIconButton(
          onClick = { model.refresh() },
          enabled = refresh != RefreshState.Running,
          modifier = Modifier.size(48.dp).semantics { contentDescription = "更新" },
        ) {
          if (refresh == RefreshState.Running) {
            CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
          } else {
            Icon(painterResource(R.drawable.ic_refresh), contentDescription = null)
          }
        }
      }
      quote.quote?.let { q ->
        val src = if (q.source == QuoteSource.FUGLE) "富果" else "證交所"
        val kind = when (q.kind) {
          QuoteKind.TRADE -> ""
          QuoteKind.BEST_BID -> "最佳買價 "
          QuoteKind.PREVIOUS_CLOSE -> "昨收 "
        }
        val t = q.at.atZone(IntradayQuote.TAIPEI).format(HM)
        val lv = step.afterDue ?: step
        val nb = Fmt.NB
        // 標籤與數值黏在一起，折行只會落在兩組之間；兩行分開寫，「距盤中價」跟卡片上的「距收盤」不會搞混。
        Text("盤中$nb$kind${Fmt.price(q.price)}（$src$nb$t）", style = MaterialTheme.typography.bodyMedium.merge(Tnum))
        Text(
          "距盤中價：加碼價$nb${NotificationText.signedPct(lv.addPrice / q.price - 1)}　減碼價$nb${NotificationText.signedPct(lv.cutPrice / q.price - 1)}",
          style = MaterialTheme.typography.bodyMedium.merge(Tnum),
        )
      }
      p.last?.let { l ->
        Text(
          "距上次${if (l.signal) "訊號" else "成交"}${Fmt.NB}${NotificationText.signedPct(step.close / l.price - 1)}（上次${Fmt.NB}${Fmt.price(l.price)}，${shortDate(l.date)}${Fmt.NB}${l.label}）",
          style = MaterialTheme.typography.bodyMedium.merge(Tnum),
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
      }
      when (refresh) {
        RefreshState.Running -> Text("FinLab 更新中…", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary)
        is RefreshState.Failed -> Text(refresh.message, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
        is RefreshState.Stale -> Text(refresh.message, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
        RefreshState.Idle -> {}
      }
      p.ledgerError?.let { Text("成交簿有誤：$it；先用模擬帳戶算，到「帳戶」修正。", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error) }
    }
  }
}

/** 入金待買：成交日是入金日的下一個交易日；那天過了還沒記，就改成提醒「還沒買」，不再說「下個交易日」。 */
@Composable
private fun PendingBanner(b: PendingBuy, today: LocalDate, onRecord: () -> Unit) {
  val depositDay = LocalDate.parse(b.date)
  val overdue = today.isAfter(NotificationText.nextTradingDay(depositDay))
  val qty = Fmt.sh(b.shares.roundToLong())
  Card(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large, colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer, contentColor = MaterialTheme.colorScheme.onPrimaryContainer)) {
    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
      if (overdue) {
        Text(Fmt.keep("${shortDate(b.date)} 入金，還沒買 $qty"), style = MaterialTheme.typography.titleMedium.merge(Tnum), fontWeight = FontWeight.Bold)
        Text("入金時估約${Fmt.NB}${Fmt.wan(b.amount)}", style = MaterialTheme.typography.bodyMedium.merge(Tnum))
      } else {
        Text(Fmt.keep("入金待買：${NotificationText.nextOpen(depositDay)}買 $qty"), style = MaterialTheme.typography.titleMedium.merge(Tnum), fontWeight = FontWeight.Bold)
        Text("${shortDate(b.date)} 入金，約${Fmt.NB}${Fmt.wan(b.amount)}", style = MaterialTheme.typography.bodyMedium.merge(Tnum))
      }
      Button(onClick = onRecord) { Text("我買了，記一筆") }
    }
  }
}

@Composable
private fun RingBlock(p: Plan, valuation: Valuation, onOpenAccount: () -> Unit) {
  val step = p.step
  // 只有價變了才重算；沒有持倉可估（理論上不會發生）就沿用收盤版的 step。
  val held = p.holdings()
  val m = remember(held, valuation.price) { held?.let { (sh, cash) -> mark(sh, cash, valuation.price) } } ?: Marked(step.weightNow * step.equity, step.equity, step.weightNow)
  Column(Modifier.fillMaxWidth().padding(vertical = 8.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
    PositionRing(m.weight, dashed = !p.real, guard = step.guard.active, dueColor = dueRingColor(step.due))
    Spacer(Modifier.height(4.dp))
    Text("股票${Fmt.NB}${Fmt.pct(m.weight)}｜預備金${Fmt.NB}${Fmt.pct(1 - m.weight)}", style = MaterialTheme.typography.bodyLarge.merge(Tnum))
    Text("總資產${Fmt.NB}約${Fmt.NB}${Fmt.wan(m.equity)}", style = MaterialTheme.typography.bodyMedium.merge(Tnum), color = MaterialTheme.colorScheme.onSurfaceVariant)
    Text(Texts.valuationNote(valuation), Modifier.testTag("valuation-note"), style = MaterialTheme.typography.bodySmall.merge(Tnum), color = MaterialTheme.colorScheme.onSurfaceVariant)
    if (!p.real) {
      FilledTonalButton(onClick = onOpenAccount) { Text(Fmt.keep("今天進場的試算（去「帳戶」填你的）")) }
    }
  }
}

/** 帳戶沒填時的進場卡：用主色、不用紅綠（不是加碼也不是減碼）。 */
@Composable
private fun EntryCard(step: NextStep, e: EntryPlan, onEnter: () -> Unit) {
  val nb = Fmt.NB
  val open = NotificationText.nextOpen(LocalDate.parse(step.asOf))
  val same = Fmt.pct(e.weight) == Fmt.pct(e.targetWeight)
  Card(
    Modifier.fillMaxWidth().testTag("entry-card"),
    shape = MaterialTheme.shapes.large,
    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer, contentColor = MaterialTheme.colorScheme.onPrimaryContainer),
  ) {
    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
      Text("今天進場（投入${nb}${Fmt.wan(e.invest)}）", style = MaterialTheme.typography.titleMedium.merge(Tnum), fontWeight = FontWeight.Bold)
      if (e.shares > 0) {
        Text(Fmt.keep("${open}買 ${Fmt.sh(e.shares)}${Fmt.about(e.shares.toDouble(), e.price)}"), style = MaterialTheme.typography.bodyLarge.merge(Tnum))
      } else {
        Text("投入${nb}${Fmt.wan(e.invest)}${nb}買不起 1 股", style = MaterialTheme.typography.bodyLarge)
      }
      val tail = if (same) "（跟策略現在一樣）" else "（策略現在是${nb}${Fmt.pct(e.targetWeight)}）"
      Text(
        Fmt.keep("預備金留${nb}${Fmt.wan(e.cashLeft)}，${NotificationText.weights(0.0, e.weight)}$tail"),
        style = MaterialTheme.typography.bodyMedium.merge(Tnum),
      )
      Text("投入金額到設定〈模擬帳戶〉改。", style = MaterialTheme.typography.bodySmall)
      if (e.shares > 0) Button(onClick = onEnter, modifier = Modifier.testTag("entry-confirm")) { Text("我照這個進場了") }
    }
  }
}

@Composable
private fun DataRow(model: AppModel, snap: MarketSnapshot) {
  val now = model.clock()
  val parts = buildList {
    val used = snap.quotaUsedMb
    val limit = snap.limitMb
    val updated = runCatching { Instant.parse(snap.updatedAt) }.getOrNull()
    val sameDay = updated != null && updated.atZone(IntradayQuote.TAIPEI).toLocalDate() == now.atZone(IntradayQuote.TAIPEI).toLocalDate()
    if (used != null && limit != null && sameDay) add("FinLab 今日配額${Fmt.NB}${Fmt.money(used)}／${Fmt.money(limit)}${Fmt.NB}MB")
    if (updated != null) add("上次更新 ${whenText(updated, now)}")
    add(model.nextScheduled()?.let { "下次 ${dayText(it, now)}${Fmt.NB}${it.atZone(IntradayQuote.TAIPEI).format(HM)}" } ?: "每天自動更新已關")
  }
  Note(parts.joinToString(" · "), Modifier.padding(horizontal = 4.dp))
}

internal fun whenText(at: Instant, now: Instant): String {
  val a = at.atZone(IntradayQuote.TAIPEI)
  return if (a.toLocalDate() == now.atZone(IntradayQuote.TAIPEI).toLocalDate()) a.format(HM) else a.format(DateTimeFormatter.ofPattern("MM-dd HH:mm"))
}

internal fun dayText(at: Instant, now: Instant): String {
  val d = at.atZone(IntradayQuote.TAIPEI).toLocalDate()
  val today = now.atZone(IntradayQuote.TAIPEI).toLocalDate()
  return when (d) {
    today -> "今天"
    today.plusDays(1) -> "明天"
    else -> d.format(MD)
  }
}
