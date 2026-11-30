package app.ladder.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.SwipeToDismissBox
import androidx.compose.material3.SwipeToDismissBoxValue
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.rememberSwipeToDismissBoxState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.ladder.Bar
import app.ladder.CashMove
import app.ladder.Position
import app.ladder.RefMode
import app.ladder.Trade
import app.ladder.engine.Ledger
import app.ladder.engine.PriceBasis
import app.ladder.engine.Valuation
import app.ladder.engine.mark
import app.ladder.engine.valuationPrice
import app.ladder.engine.LedgerException
import app.ladder.quote.IntradayQuote
import kotlinx.coroutines.launch

/** 記成交表單開著的時候是哪一筆：新的（可能帶首頁的預填）或改舊的。 */
sealed interface TradeSheetMode {
  data class New(val draft: TradeDraft?) : TradeSheetMode
  data class Edit(val trade: Trade) : TradeSheetMode
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AccountScreen(model: AppModel, draft: TradeDraft?, onDraftConsumed: () -> Unit, initialSheet: AccountSheet? = null) {
  val settings by model.store.settings.collectAsStateWithLifecycle()
  val rules by model.store.rules.collectAsStateWithLifecycle()
  val sim by model.store.sim.collectAsStateWithLifecycle()
  val opening by model.store.opening.collectAsStateWithLifecycle()
  val trades by model.store.trades.collectAsStateWithLifecycle()
  val moves by model.store.cashMoves.collectAsStateWithLifecycle()
  val snap by model.snapshot.collectAsStateWithLifecycle()
  val quote by model.quote.collectAsStateWithLifecycle()
  val bars: List<Bar> = snap?.bars ?: emptyList()
  val close = bars.lastOrNull()?.rawClose
  val result = remember(bars, rules, opening, trades, moves) { runCatching { Ledger.position(opening, trades, moves, rules, bars) } }
  val pos = result.getOrNull()
  val guardActive = remember(bars, rules, sim, opening, trades, moves) {
    if (bars.isEmpty()) false else runCatching { plan(bars, rules, sim, opening, trades, moves).step.guard.active }.getOrDefault(false)
  }
  val snackbar = remember { SnackbarHostState() }
  val scope = rememberCoroutineScope()
  var sheet by remember { mutableStateOf(initialSheet) }
  val today = model.clock().atZone(IntradayQuote.TAIPEI).toLocalDate().toString()

  LaunchedEffect(draft) {
    if (draft != null) {
      sheet = AccountSheet.Trade(TradeSheetMode.New(draft))
      onDraftConsumed()
    }
  }

  fun undoable(message: String, undo: () -> Unit) {
    scope.launch {
      if (snackbar.showSnackbar(message, actionLabel = "復原", duration = SnackbarDuration.Long) == SnackbarResult.ActionPerformed) undo()
    }
  }

  Scaffold(topBar = { TopAppBar(title = { Text("帳戶") }) }, snackbarHost = { SnackbarHost(snackbar) }) { padding ->
    Box(Modifier.fillMaxSize().padding(top = padding.calculateTopPadding()), contentAlignment = Alignment.TopCenter) {
      LazyColumn(
        Modifier.widthIn(max = 720.dp).fillMaxSize().testTag("account-list"),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = padding.calculateBottomPadding() + 24.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        item {
          if (pos != null) PositionCard(pos, bars.lastOrNull()?.let { valuationPrice(quote.quote, it, model.clock()) }) else ErrorCard(result.exceptionOrNull()?.message ?: "成交簿有誤")
        }
        item {
          FlowRow(Modifier.fillMaxWidth().padding(vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { sheet = AccountSheet.Trade(TradeSheetMode.New(null)) }) { Text("記一筆成交") }
            FilledTonalButton(onClick = { sheet = AccountSheet.Deposit }) { Text("入金／出金") }
            OutlinedButton(onClick = { sheet = AccountSheet.Opening }) { Text(if (opening.date.isEmpty() && opening.shares == 0.0 && opening.cash == 0.0) "填期初持倉" else "期初持倉") }
          }
        }
        if (opening.date.isNotEmpty() || opening.shares > 0 || opening.cash > 0) {
          item {
            Note("期初${Fmt.NB}${opening.date.ifEmpty { "（沒填日期）" }}：${Fmt.sh(opening.shares)}、均價${Fmt.NB}${Fmt.price(opening.avgCost)}、預備金${Fmt.NB}${Fmt.money(opening.cash)}", Modifier.padding(horizontal = 4.dp))
          }
        }
        item { SectionTitle("成交簿（${trades.size} 筆）") }
        if (trades.isEmpty()) item { Note("還沒有成交。到價買賣後按「記一筆成交」，或從首頁「我買了，記一筆」。", Modifier.padding(horizontal = 4.dp)) }
        items(trades.asReversed(), key = { it.id }) { t ->
          SwipeRow(onDelete = {
            val removed = model.store.deleteTrade(t.id)
            if (removed != null) undoable("已刪除 ${removed.date} ${Texts.kind(removed.kind)}") { model.store.upsertTrade(removed) }
          }) {
            TradeRow(t, rules) { sheet = AccountSheet.Trade(TradeSheetMode.Edit(t)) }
          }
        }
        item { SectionTitle("入金／出金（${moves.size} 筆）") }
        items(moveKeys(moves.asReversed()), key = { it.first }) { (_, m) ->
          SwipeRow(onDelete = {
            if (model.store.removeCashMove(m)) undoable("已刪除 ${m.date} ${if (m.amount >= 0) "入金" else "出金"}") { model.store.addCashMove(m) }
          }) { MoveRow(m) }
        }
        item {
          Group("入金提醒", titleInset = 4.dp) {
            SwitchRow("每月入金提醒", "只是提醒，不自動入帳；每次金額可以不同", settings.depositReminder, { v -> model.store.updateSettings { it.copy(depositReminder = v) } })
            if (settings.depositReminder) {
              NumberRow("每月幾號", "那天早上 9 點提醒；沒有那一天就用月底", settings.depositReminderDay.toDouble(), { v -> model.store.updateSettings { it.copy(depositReminderDay = v.toInt()) } }, min = 1.0, max = 31.0)
              NumberRow("建議金額", "提醒裡寫的金額，入金時可改", settings.depositReminderAmount, { v -> model.store.updateSettings { it.copy(depositReminderAmount = v) } }, step = 1000.0, max = 1e9, suffix = "元")
            }
          }
        }
        item { Note(Texts.ACCOUNT_FOOTNOTE, Modifier.padding(horizontal = 4.dp, vertical = 8.dp)) }
      }
    }
  }

  when (val s = sheet) {
    is AccountSheet.Trade -> TradeSheet(
      mode = s.mode,
      bars = bars,
      rules = rules,
      opening = (s.mode as? TradeSheetMode.New)?.draft?.openingOnSave ?: opening,
      openingNote = (s.mode as? TradeSheetMode.New)?.draft?.openingOnSave?.let { Texts.openingOnSaveNote(it) },
      trades = trades,
      moves = moves,
      today = today,
      onDismiss = { sheet = null },
      onSave = { t, pendingId ->
        val entryOpening = (s.mode as? TradeSheetMode.New)?.draft?.openingOnSave
        if (entryOpening != null) model.store.recordEntry(entryOpening, t) else model.store.upsertTrade(t)
        if (t.kind == app.ladder.TradeKind.CONTRIB_BUY) {
          val pending = model.store.pendingBuys.value
          (pendingId ?: pending.firstOrNull()?.id)?.let { model.store.removePendingBuy(it) }
        }
        sheet = null
        scope.launch { snackbar.showSnackbar("已記下 ${t.date} ${Texts.kind(t.kind)}") }
      },
    )
    AccountSheet.Deposit -> DepositSheet(
      position = pos,
      close = close,
      policy = sim.contribution.policy,
      initialWeight = sim.initialWeight,
      guardActive = guardActive,
      rules = rules,
      today = today,
      onDismiss = { sheet = null },
      onSave = { move, buy ->
        model.store.addCashMove(move)
        if (buy != null) model.store.addPendingBuy(buy.copy(id = model.store.newTradeId()))
        sheet = null
      },
    )
    AccountSheet.Opening -> OpeningSheet(opening, showRef = rules.refMode == RefMode.MY_FILL_PRICE, tradeCount = trades.size, onDismiss = { sheet = null }, onSave = {
      model.store.setOpening(it)
      sheet = null
    })
    null -> {}
  }
}

sealed interface AccountSheet {
  data class Trade(val mode: TradeSheetMode) : AccountSheet
  data object Deposit : AccountSheet
  data object Opening : AccountSheet
}

@Composable
private fun SectionTitle(text: String) {
  Text(text, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(start = 4.dp, top = 12.dp))
}

@Composable
private fun ErrorCard(message: String) {
  Card(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large, colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer, contentColor = MaterialTheme.colorScheme.onErrorContainer)) {
    Column(Modifier.padding(16.dp)) {
      Text("成交簿有誤", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
      Text("$message。找出那一筆改掉或刪掉，持倉才算得出來。", style = MaterialTheme.typography.bodyMedium)
    }
  }
}

@Composable
private fun PositionCard(pos: Position, valuation: Valuation?) {
  Card(Modifier.fillMaxWidth().testTag("position-card"), shape = MaterialTheme.shapes.large, colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)) {
    Column(Modifier.padding(16.dp)) {
      Row(verticalAlignment = Alignment.Bottom) {
        Text(Fmt.sh(pos.shares), style = MaterialTheme.typography.headlineMedium.merge(Tnum), fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
        Text("平均成本${Fmt.NB}${Fmt.price(pos.avgCost)}", style = MaterialTheme.typography.bodyLarge.merge(Tnum), color = MaterialTheme.colorScheme.onSurfaceVariant)
      }
      if (valuation != null) {
        Text(Texts.valuationNote(valuation), Modifier.testTag("valuation-note"), style = MaterialTheme.typography.bodySmall.merge(Tnum), color = MaterialTheme.colorScheme.onSurfaceVariant)
      }
      HorizontalDivider(Modifier.padding(vertical = 8.dp), color = MaterialTheme.colorScheme.outlineVariant)
      if (valuation != null) {
        val m = mark(pos.shares, pos.cash, valuation.price)
        val un = pos.unrealizedPnl(valuation.price)
        val unPct = if (pos.costBasis > 0) un / pos.costBasis else 0.0
        val basisWord = when (val b = valuation.basis) {
          is PriceBasis.Intraday -> if (b.closing) "今天收盤" else "盤中"
          is PriceBasis.Close -> "收盤"
        }
        // 帳戶頁一律寫完整數字，「萬」只用在首頁摘要。
        StatRow("市值（$basisWord${Fmt.NB}${Fmt.price(valuation.price)}）", Fmt.money(m.stockValue))
        StatRow("未實現損益", "${Fmt.signedMoney(un)}（${Fmt.pct(unPct, sign = true)}）", valueColor = pnlColor(un))
        StatRow("總損益", Texts.totalPnl(pos, valuation.price), Modifier.testTag("total-pnl"), valueColor = pnlColor(pos.totalPnl(valuation.price)))
        StatRow("總資產", Fmt.money(m.equity))
        StatRow("持股比例", Fmt.pct(m.weight))
      } else {
        StatRow("市值", "還沒有行情")
      }
      StatRow("已實現損益", Fmt.signedMoney(pos.realizedPnl), valueColor = pnlColor(pos.realizedPnl))
      StatRow("預備金", Fmt.money(pos.cash))
      StatRow("累計手續費與稅", Fmt.money(pos.feesPaid))
      StatRow("淨入金", Fmt.signedMoney(pos.netDeposits))
    }
  }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SwipeRow(onDelete: () -> Unit, content: @Composable () -> Unit) {
  val state = rememberSwipeToDismissBoxState()
  val scope = rememberCoroutineScope()
  SwipeToDismissBox(
    state = state,
    enableDismissFromStartToEnd = false,
    // 先歸位再刪：按「復原」後同一個 key 回到清單時，LazyColumn 會沿用這格的狀態，停在「已滑開」會馬上再刪一次。
    onDismiss = {
      if (it == SwipeToDismissBoxValue.EndToStart) {
        scope.launch {
          state.reset()
          onDelete()
        }
      }
    },
    backgroundContent = {
      Box(
        Modifier.fillMaxSize().background(MaterialTheme.colorScheme.errorContainer, MaterialTheme.shapes.large).padding(horizontal = 20.dp),
        contentAlignment = Alignment.CenterEnd,
      ) { Text("刪除", color = MaterialTheme.colorScheme.onErrorContainer, style = MaterialTheme.typography.labelLarge) }
    },
  ) { content() }
}

@Composable
private fun TradeRow(t: Trade, rules: app.ladder.Rules, onClick: () -> Unit) {
  val gross = t.shares * t.price
  val fee = t.fee ?: Ledger.estFee(gross, rules)
  val tax = if (t.side == app.ladder.Side.SELL) t.tax ?: Ledger.estTax(gross, rules) else 0.0
  val sideColor = if (t.side == app.ladder.Side.BUY) Market.colors.add else Market.colors.cut
  Card(
    Modifier.fillMaxWidth().clickable(onClick = onClick).testTag("trade-${t.id}"),
    shape = MaterialTheme.shapes.large,
    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
  ) {
    Row(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
      Column(Modifier.weight(1f)) {
        Text("${t.date}　${Texts.kind(t.kind)}", style = MaterialTheme.typography.bodyLarge.merge(Tnum))
        Text(
          "收付（含費）${Fmt.NB}${Fmt.signedMoney(tradeCashFlow(t, rules))}",
          style = MaterialTheme.typography.bodySmall.merge(Tnum),
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
          "費＋稅${Fmt.NB}${Fmt.money(fee + tax)}${if (t.fee == null) "（估）" else ""}" + if (t.note.isNotEmpty()) "　${t.note}" else "",
          style = MaterialTheme.typography.bodySmall.merge(Tnum),
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
      }
      Column(horizontalAlignment = Alignment.End) {
        Text("${Texts.side(t.side)} ${Fmt.sh(t.shares)}", style = MaterialTheme.typography.bodyLarge.merge(Tnum), color = sideColor, fontWeight = FontWeight.Medium)
        Text("@${Fmt.NB}${Fmt.price(t.price)}", style = MaterialTheme.typography.bodySmall.merge(Tnum), color = MaterialTheme.colorScheme.onSurfaceVariant)
      }
    }
  }
}

/** 成交簿的「收付（含費）」：買進＝−（股數×價＋費），賣出＝＋（股數×價−費−稅）；費稅沒填就照設定的費率估，跟 Ledger 同一套。 */
internal fun tradeCashFlow(t: Trade, rules: app.ladder.Rules): Double {
  val gross = t.shares * t.price
  val fee = t.fee ?: Ledger.estFee(gross, rules)
  return if (t.side == app.ladder.Side.BUY) -(gross + fee) else gross - fee - (t.tax ?: Ledger.estTax(gross, rules))
}

@Composable
private fun MoveRow(m: CashMove) {
  Card(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large, colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)) {
    Row(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
      Column(Modifier.weight(1f)) {
        Text("${m.date}　${if (m.amount >= 0) "入金" else "出金"}", style = MaterialTheme.typography.bodyLarge.merge(Tnum))
        if (m.note.isNotEmpty()) Note(m.note)
      }
      Text(Fmt.signedMoney(m.amount), style = MaterialTheme.typography.bodyLarge.merge(Tnum))
    }
  }
}

/** CashMove 沒有 id：用內容＋第幾個相同的當 key，刪掉一筆時滑動狀態不會跑到下一筆身上。 */
private fun moveKeys(list: List<CashMove>): List<Pair<String, CashMove>> {
  val seen = HashMap<CashMove, Int>()
  return list.map { m ->
    val n = seen.merge(m, 1, Int::plus)!!
    "${m.date}|${m.amount}|${m.note}|$n" to m
  }
}

/** 候選清單（改一筆或加一筆）算得出持倉才放行；賣超過回 LedgerException 的訊息。 */
internal fun previewPosition(opening: app.ladder.Opening, trades: List<Trade>, candidate: Trade, moves: List<CashMove>, rules: app.ladder.Rules, bars: List<Bar>): Result<Position> {
  val list = if (trades.any { it.id == candidate.id }) trades.map { if (it.id == candidate.id) candidate else it } else trades + candidate
  return try {
    Result.success(Ledger.position(opening, list, moves, rules, bars))
  } catch (e: LedgerException) {
    Result.failure(e)
  }
}
