package app.ladder.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import app.ladder.Bar
import app.ladder.CashMove
import app.ladder.ContribPolicy
import app.ladder.Opening
import app.ladder.PendingBuy
import app.ladder.Position
import app.ladder.Rules
import app.ladder.Side
import app.ladder.Trade
import app.ladder.TradeKind
import app.ladder.engine.Ledger
import app.ladder.work.NotificationText
import java.time.DayOfWeek
import java.time.LocalDate
import java.util.UUID

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun Sheet(title: String, onDismiss: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
  ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
    Column(
      Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(bottom = 16.dp).navigationBarsPadding(),
      verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      Text(title, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
      content()
    }
  }
}

@Composable
private fun Field(label: String, value: String, onChange: (String) -> Unit, modifier: Modifier = Modifier, keyboard: KeyboardType = KeyboardType.Decimal, error: Boolean = false, placeholder: String? = null, supporting: String? = null, tag: String? = null, transformation: VisualTransformation = VisualTransformation.None) {
  OutlinedTextField(
    value = value,
    onValueChange = onChange,
    label = { Text(label) },
    singleLine = true,
    isError = error,
    placeholder = placeholder?.let { { Text(it) } },
    supportingText = supporting?.let { { Text(it) } },
    textStyle = MaterialTheme.typography.bodyLarge.merge(Tnum),
    keyboardOptions = KeyboardOptions(keyboardType = keyboard),
    visualTransformation = transformation,
    modifier = modifier.let { if (tag != null) it.testTag(tag) else it },
  )
}

@Composable
private fun SheetButtons(saveLabel: String, enabled: Boolean, onCancel: () -> Unit, onSave: () -> Unit, extra: (@Composable () -> Unit)? = null) {
  Row(Modifier.fillMaxWidth().padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp, androidx.compose.ui.Alignment.End)) {
    extra?.invoke()
    Spacer(Modifier.weight(1f))
    TextButton(onClick = onCancel) { Text("取消") }
    Button(onClick = onSave, enabled = enabled, modifier = Modifier.testTag("sheet-save")) { Text(saveLabel) }
  }
}

/** 紅色在這個 App 是加碼／買，所以「提醒但不擋」用琥珀色；只有真的存不了才用 error。 */
private enum class Tone { Normal, Warn, Error }

@Composable
private fun PreviewBox(text: String, tone: Tone) {
  val m = Market.colors
  Surface(
    color = when (tone) {
      Tone.Normal -> MaterialTheme.colorScheme.secondaryContainer
      Tone.Warn -> m.warnContainer
      Tone.Error -> MaterialTheme.colorScheme.errorContainer
    },
    contentColor = when (tone) {
      Tone.Normal -> MaterialTheme.colorScheme.onSecondaryContainer
      Tone.Warn -> m.onWarnContainer
      Tone.Error -> MaterialTheme.colorScheme.onErrorContainer
    },
    shape = MaterialTheme.shapes.medium,
    modifier = Modifier.fillMaxWidth().testTag("sheet-preview"),
  ) {
    Text(Fmt.keep(text), style = MaterialTheme.typography.bodyLarge.merge(Tnum), modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp))
  }
}

private fun defaultSide(k: TradeKind): Side? = when (k) {
  TradeKind.ADD, TradeKind.CONTRIB_BUY, TradeKind.RESTORE -> Side.BUY
  TradeKind.CUT, TradeKind.DERISK -> Side.SELL
  TradeKind.MANUAL -> null
}

private fun numText(v: Double?, decimals: Int): String = v?.let { fmtNum(it, decimals) } ?: ""

private val MONTH_DAY: java.time.format.DateTimeFormatter = java.time.format.DateTimeFormatter.ofPattern("MM-dd")

/** Ledger 的錯誤訊息是引擎寫的（「賣 5000 股，但只有 1000 股」），這裡把數字與「股」黏起來，折行才不會拆開。 */
private fun glueUnits(message: String): String = message.replace(Regex("(\\d) 股"), "$1${Fmt.NB}股")

/**
 * 記一筆或改一筆成交。費與稅沒動過就存 null（照設定的費率估，跟 Ledger 的規則一致）；改過就存實付金額。
 * 送出前用候選清單跑一次 Ledger：賣超過持股就顯示原因、不能存。
 */
@Composable
fun TradeSheet(
  mode: TradeSheetMode,
  bars: List<Bar>,
  rules: Rules,
  opening: Opening,
  openingNote: String? = null,
  trades: List<Trade>,
  moves: List<CashMove>,
  today: String,
  onDismiss: () -> Unit,
  onSave: (Trade, String?) -> Unit,
) {
  val existing = (mode as? TradeSheetMode.Edit)?.trade
  val draft = (mode as? TradeSheetMode.New)?.draft
  val id = remember { existing?.id ?: UUID.randomUUID().toString() }
  var kind by remember { mutableStateOf(existing?.kind ?: draft?.kind ?: TradeKind.MANUAL) }
  var side by remember { mutableStateOf(existing?.side ?: draft?.side ?: defaultSide(kind) ?: Side.BUY) }
  // 類型決定買賣，只有「自己決定」能選；舊資料裡類型與買賣對不上的那一筆不鎖，才改得回來。
  val lockedSide = defaultSide(kind)?.takeIf { existing == null || existing.kind != kind || existing.side == it }
  val sideEff = lockedSide ?: side
  var date by remember { mutableStateOf(existing?.date ?: today) }
  var sharesText by remember { mutableStateOf(existing?.shares?.let { numText(it, 4) } ?: draft?.shares?.takeIf { it > 0 }?.toString() ?: "") }
  var priceText by remember { mutableStateOf(numText(existing?.price, 2)) }
  var feeText by remember { mutableStateOf(numText(existing?.fee, 0)) }
  var feeEdited by remember { mutableStateOf(existing?.fee != null) }
  var taxText by remember { mutableStateOf(numText(existing?.tax, 0)) }
  var taxEdited by remember { mutableStateOf(existing?.tax != null) }
  var sigDateText by remember { mutableStateOf(existing?.signalDate ?: "") }
  var sigCloseText by remember { mutableStateOf(existing?.signalClose?.takeIf { it > 0 }?.let { numText(it, 2) } ?: "") }
  var sigEdited by remember { mutableStateOf(existing != null && existing.signalClose > 0) }
  var note by remember { mutableStateOf(existing?.note ?: "") }

  val shares = sharesText.toDoubleOrNull()?.takeIf { it > 0 }
  val price = priceText.toDoubleOrNull()?.takeIf { it > 0 }
  val parsedDate = parseDate(date)
  val dateOk = parsedDate != null
  val close = bars.lastOrNull()?.rawClose
  val gross = (shares ?: 0.0) * (price ?: 0.0)
  val feeShown = if (feeEdited) feeText else fmtNum(Ledger.estFee(gross, rules), 0)
  val taxShown = if (taxEdited) taxText else fmtNum(Ledger.estTax(gross, rules), 0)
  val needsSignal = kind == TradeKind.ADD || kind == TradeKind.CUT
  val sig = remember(date, bars) { if (dateOk) Ledger.signalFor(bars, date) else null }
  val sigDateShown = if (sigEdited) sigDateText else sig?.first ?: ""
  val sigCloseShown = if (sigEdited) sigCloseText else sig?.second?.let { numText(it, 2) } ?: ""
  val fee = if (feeEdited) feeText.toDoubleOrNull() else null
  val tax = if (taxEdited && sideEff == Side.SELL) taxText.toDoubleOrNull() else null
  val feeOk = !feeEdited || (fee != null && fee >= 0)
  val taxOk = !taxEdited || sideEff == Side.BUY || (tax != null && tax >= 0)

  val candidate = if (shares != null && price != null && dateOk && feeOk && taxOk) {
    Trade(
      id = id,
      date = date.trim(),
      side = sideEff,
      shares = shares,
      price = price,
      fee = fee,
      tax = tax,
      kind = kind,
      signalDate = if (needsSignal) sigDateShown.trim() else "",
      signalClose = if (needsSignal) sigCloseShown.toDoubleOrNull() ?: 0.0 else 0.0,
      note = note.trim(),
    )
  } else {
    null
  }
  val preview = candidate?.let { previewPosition(opening, trades, it, moves, rules, bars) }

  Sheet(if (existing != null) "修改這筆成交" else "記一筆成交", onDismiss) {
    if (openingNote != null) Note(openingNote)
    Text("類型", style = MaterialTheme.typography.labelLarge)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
      TradeKind.entries.forEach { k ->
        FilterChip(
          selected = kind == k,
          onClick = {
            kind = k
            defaultSide(k)?.let { side = it }
          },
          label = { Text(Texts.kind(k)) },
        )
      }
    }
    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth().testTag("trade-side")) {
      listOf(Side.BUY, Side.SELL).forEachIndexed { i, s ->
        SegmentedButton(
          selected = sideEff == s,
          onClick = { side = s },
          enabled = lockedSide == null,
          shape = SegmentedButtonDefaults.itemShape(i, 2),
          label = { Text(if (s == Side.BUY) "買進" else "賣出") },
        )
      }
    }
    if (lockedSide != null) Note("「${Texts.kind(kind)}」一定是${Texts.side(lockedSide)}；要自己選買賣，類型選「自己決定」。")
    val weekend = parsedDate?.takeIf { it.dayOfWeek == DayOfWeek.SATURDAY || it.dayOfWeek == DayOfWeek.SUNDAY }
    Field(
      "成交日期", date, { date = it }, Modifier.fillMaxWidth(), KeyboardType.Ascii, error = !dateOk,
      supporting = when {
        !dateOk -> "格式 2026-11-30"
        weekend != null -> "${weekend.format(MONTH_DAY)} 是週${NotificationText.weekday(weekend)}，不是交易日；確定嗎？"
        else -> null
      },
      tag = "trade-date",
    )
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
      Field("股數（可零股）", sharesText, { sharesText = it }, Modifier.weight(1f), error = sharesText.isNotEmpty() && shares == null, tag = "trade-shares")
      Field(
        "成交價", priceText, { priceText = it }, Modifier.weight(1f), error = priceText.isNotEmpty() && price == null,
        supporting = if (close != null) "實際成交價（今收${Fmt.NB}${Fmt.price(close)}）" else "你實際的價", tag = "trade-price",
      )
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
      Field("手續費（元）", feeShown, {
        feeEdited = true
        feeText = it
      }, Modifier.weight(1f), error = !feeOk, supporting = if (feeEdited) "照對帳單" else "預估，可改", tag = "trade-fee")
      if (sideEff == Side.SELL) {
        Field("證交稅（元）", taxShown, {
          taxEdited = true
          taxText = it
        }, Modifier.weight(1f), error = !taxOk, supporting = if (taxEdited) "照對帳單" else "預估，可改", tag = "trade-tax")
      }
    }
    if (needsSignal) {
      Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Field("訊號日", sigDateShown, {
          if (!sigEdited) sigCloseText = sigCloseShown
          sigEdited = true
          sigDateText = it
        }, Modifier.weight(1f), KeyboardType.Ascii, supporting = "成交日前一個交易日")
        Field("訊號收盤", sigCloseShown, {
          if (!sigEdited) sigDateText = sigDateShown
          sigEdited = true
          sigCloseText = it
        }, Modifier.weight(1f), supporting = "下一個價位從這裡算")
      }
    }
    Field("備註", note, { note = it }, Modifier.fillMaxWidth(), KeyboardType.Text)
    when {
      preview == null -> PreviewBox("填好股數與成交價，這裡會顯示送出後的持倉", Tone.Normal)
      preview.isFailure -> PreviewBox("${glueUnits(preview.exceptionOrNull()?.message.orEmpty())}，不能存", Tone.Error)
      else -> {
        val p = preview.getOrThrow()
        val held = "送出後：${Fmt.sh(p.shares)}、均價${Fmt.NB}${Fmt.price(p.avgCost)}、預備金${Fmt.NB}"
        // 買超過預備金不擋（可能是入金還沒記），但要看得出來。
        if (p.cash < -0.5) {
          PreviewBox("$held${Fmt.signedMoney(p.cash)}（不夠，入金記了嗎？）", Tone.Warn)
        } else {
          PreviewBox("$held${Fmt.money(p.cash)}", Tone.Normal)
        }
      }
    }
    SheetButtons(if (existing != null) "儲存" else "記下", enabled = preview?.isSuccess == true, onCancel = onDismiss, onSave = { candidate?.let { onSave(it, draft?.pendingId) } })
  }
}

/**
 * 入金／出金。入金照 [policy] 預覽要買幾股（可改股數、可選全部進預備金），買的部分存成待辦；出金只從預備金扣。
 * [position] 是現在的真實持倉（成交簿有誤時是 null，就當沒有持倉）。
 */
@Composable
fun DepositSheet(
  position: Position?,
  close: Double?,
  policy: ContribPolicy,
  initialWeight: Double,
  guardActive: Boolean,
  rules: Rules,
  today: String,
  onDismiss: () -> Unit,
  onSave: (CashMove, PendingBuy?) -> Unit,
) {
  var withdraw by remember { mutableStateOf(false) }
  var amountText by remember { mutableStateOf("") }
  var date by remember { mutableStateOf(today) }
  var note by remember { mutableStateOf("") }
  var allCash by remember { mutableStateOf(false) }
  var sharesText by remember { mutableStateOf("") }
  var sharesEdited by remember { mutableStateOf(false) }

  val amount = amountText.toDoubleOrNull()?.takeIf { it > 0 }
  val parsedDeposit = parseDate(date)
  val dateOk = parsedDeposit != null
  val empty = position == null || (position.shares <= 0 && position.cash <= 0)
  val weight = if (empty || close == null) initialWeight else weightOf(position, close)
  val split = if (amount != null && close != null) depositSplit(amount, policy, weight, initialWeight, guardActive, close, rules) else null
  val shares: Long = when {
    allCash || close == null -> 0
    sharesEdited -> sharesText.toLongOrNull() ?: -1
    else -> split?.shares ?: 0
  }
  val buy = if (close != null && shares > 0) shares * close else 0.0
  // 其餘進預備金要扣掉這筆買進的預估手續費，不然預備金會比真的多。
  val fee = if (buy > 0) Ledger.estFee(buy, rules) else 0.0
  val cash = position?.cash ?: 0.0
  val open = NotificationText.nextOpen(parsedDeposit ?: LocalDate.parse(today))

  val problem: String? = when {
    amount == null -> null
    !dateOk -> "日期格式 2026-11-30"
    withdraw && amount > cash + 1e-6 -> "預備金只有${Fmt.NB}${Fmt.money(cash)}${Fmt.NB}元，不夠；要先賣股票再出金"
    !withdraw && shares < 0 -> "股數要是整數"
    !withdraw && buy + fee > amount + 1e-6 -> "買 ${Fmt.sh(shares)}要約${Fmt.NB}${Fmt.money(buy + fee)}${Fmt.NB}元（含預估手續費），超過這次入金"
    else -> null
  }

  Sheet("入金／出金", onDismiss) {
    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
      SegmentedButton(selected = !withdraw, onClick = { withdraw = false }, shape = SegmentedButtonDefaults.itemShape(0, 2), label = { Text("入金") })
      SegmentedButton(selected = withdraw, onClick = { withdraw = true }, shape = SegmentedButtonDefaults.itemShape(1, 2), label = { Text("出金") })
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
      Field(
        "金額（元）", amountText, { amountText = cleanAmount(it) }, Modifier.weight(1f), error = amountText.isNotEmpty() && amount == null,
        tag = "deposit-amount", transformation = ThousandsTransformation,
      )
      Field("日期", date, { date = it }, Modifier.weight(1f), KeyboardType.Ascii, error = !dateOk)
    }
    Field("備註", note, { note = it }, Modifier.fillMaxWidth(), KeyboardType.Text)
    if (!withdraw) {
      if (close == null) {
        Note("還沒有行情，這筆全部進預備金。")
      } else {
        SwitchRow("全部進預備金", "不買，等下次加碼", allCash, { allCash = it })
        if (!allCash) {
          Field(
            "下個交易日開盤買幾股",
            if (sharesEdited) sharesText else split?.shares?.toString() ?: "",
            {
              sharesEdited = true
              sharesText = it
            },
            Modifier.width(200.dp),
            KeyboardType.Number,
            error = shares < 0,
            supporting = "照收盤 ${Fmt.price(close)} 估",
            tag = "deposit-shares",
          )
        }
      }
    }
    if (amount != null) {
      val text = when {
        problem != null -> problem
        withdraw -> "從預備金扣${Fmt.NB}${Fmt.money(amount)}，剩${Fmt.NB}${Fmt.money(cash - amount)}"
        shares > 0 ->
          "照『${Texts.policy(policy)}』：${open}買 ${Fmt.sh(shares)}${Fmt.about(shares.toDouble(), close ?: 0.0)}，" +
            "其餘${Fmt.NB}${Fmt.money(amount - buy - fee)}${Fmt.NB}進預備金（已扣預估手續費${Fmt.NB}${Fmt.money(fee)}）"
        allCash -> "全部${Fmt.NB}${Fmt.money(amount)}${Fmt.NB}進預備金"
        else -> "照『${Texts.policy(policy)}』：全部${Fmt.NB}${Fmt.money(amount)}${Fmt.NB}進預備金"
      }
      PreviewBox(text, if (problem != null) Tone.Error else Tone.Normal)
    }
    SheetButtons("確認", enabled = amount != null && problem == null, onCancel = onDismiss, onSave = {
      val a = amount ?: return@SheetButtons
      val move = CashMove(date.trim(), if (withdraw) -a else a, note.trim())
      val pending = if (!withdraw && shares > 0) PendingBuy("", date.trim(), shares.toDouble(), buy) else null
      onSave(move, pending)
    })
  }
}

@Composable
/** [showRef]＝只有「參考價用：我的成交價」才需要期初的參考價；其他模式隱藏，儲存時保留原值。 */
fun OpeningSheet(opening: Opening, showRef: Boolean, tradeCount: Int, onDismiss: () -> Unit, onSave: (Opening) -> Unit) {
  var date by remember { mutableStateOf(opening.date) }
  var shares by remember { mutableStateOf(numText(opening.shares.takeIf { it > 0 }, 4)) }
  var avg by remember { mutableStateOf(numText(opening.avgCost.takeIf { it > 0 }, 4)) }
  var cash by remember { mutableStateOf(numText(opening.cash.takeIf { it != 0.0 }, 2)) }
  var ref by remember { mutableStateOf(numText(opening.refPrice.takeIf { it > 0 }, 2)) }
  var askClear by remember { mutableStateOf(false) }
  val dateOk = date.isBlank() || parseDate(date) != null
  fun num(s: String): Double? = if (s.isBlank()) 0.0 else s.toDoubleOrNull()?.takeIf { it >= 0 }
  val ok = dateOk && num(shares) != null && num(avg) != null && num(cash) != null && (!showRef || num(ref) != null)
  Sheet("期初持倉", onDismiss) {
    Note("開始用 App 那天的持倉。之前的成交不用一筆筆補，填總股數、平均成本、預備金就好。")
    Field("日期", date, { date = it }, Modifier.fillMaxWidth(), KeyboardType.Ascii, error = !dateOk, placeholder = "2026-11-01")
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
      Field("股數（可零股）", shares, { shares = it }, Modifier.weight(1f), error = num(shares) == null)
      Field("平均成本", avg, { avg = it }, Modifier.weight(1f), error = num(avg) == null)
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
      Field("預備金（元）", cash, { cash = it }, Modifier.weight(1f), error = num(cash) == null)
      if (showRef) {
        Field("參考價", ref, { ref = it }, Modifier.weight(1f), error = num(ref) == null, placeholder = "空白＝那天收盤")
      } else {
        Spacer(Modifier.weight(1f))
      }
    }
    SheetButtons("儲存", enabled = ok, onCancel = onDismiss, onSave = {
      onSave(Opening(date.trim(), num(shares)!!, num(avg)!!, num(cash)!!, if (showRef) num(ref)!! else opening.refPrice))
    }, extra = {
      TextButton(onClick = { if (tradeCount > 0) askClear = true else onSave(Opening()) }) { Text("清除期初") }
    })
    if (askClear) {
      AlertDialog(
        onDismissRequest = { askClear = false },
        title = { Text("清除期初") },
        text = { Text("成交簿還有 $tradeCount 筆，只清期初？") },
        confirmButton = { TextButton(onClick = { onSave(Opening()) }, modifier = Modifier.testTag("clear-opening-confirm")) { Text("只清期初") } },
        dismissButton = { TextButton(onClick = { askClear = false }, modifier = Modifier.testTag("clear-opening-cancel")) { Text("取消") } },
      )
    }
  }
}
