package app.ladder.ui

import app.ladder.Action
import app.ladder.ContribPolicy
import app.ladder.Guard
import app.ladder.Side
import app.ladder.SizeMode
import app.ladder.TradeKind
import app.ladder.store.SyncDirection
import app.ladder.store.SyncState
import app.ladder.sync.SyncError
import app.ladder.sync.SyncStatus
import app.ladder.update.UpdateError

/** 給人看的名稱與說明；正本在 docs/畫面.md。 */
object Texts {
  private val HM = java.time.format.DateTimeFormatter.ofPattern("HH:mm")

  /** 持股環與持倉卡下方那一行：這些數字是用哪個價算的。 */
  fun valuationNote(v: app.ladder.engine.Valuation): String = when (val b = v.basis) {
    is app.ladder.engine.PriceBasis.Intraday ->
      if (b.closing) "依今天收盤${Fmt.NB}${Fmt.price(v.price)}（${source(b.source)}）"
      else "依盤中${Fmt.NB}${Fmt.price(v.price)}（${source(b.source)}${Fmt.NB}${b.at.atZone(app.ladder.quote.IntradayQuote.TAIPEI).format(HM)}）"
    is app.ladder.engine.PriceBasis.Close -> "依${Fmt.NB}${b.date.drop(5)}${Fmt.NB}收盤"
  }

  /** 帳戶頁「總損益」那格：「+12,345（+8.2%）」。 */
  fun totalPnl(p: app.ladder.Position, price: Double): String =
    Fmt.signedMoney(p.totalPnl(price)) + (p.totalPnlPct(price)?.let { "（${Fmt.pct(it, sign = true)}）" } ?: "")

  /** 手錶「持股 69%」上面那行：「未實現損益 +6,858 元」，完整金額（使用者 2026-11-30：「持股 71% 上方要寫未實現損益XXXX原」）。 */
  /** 手錶中央大字：未實現損益占成本「+6.2%」；成本不是正數回 null。 */
  fun unrealizedPct(p: app.ladder.Position, price: Double): String? =
    p.costBasis.takeIf { it > 0 }?.let { Fmt.pct(p.unrealizedPnl(price) / it, sign = true) }

  fun unrealizedShort(p: app.ladder.Position, price: Double): String =
    "未實現損益${Fmt.NB}${Fmt.signedMoney(p.unrealizedPnl(price))}${Fmt.NB}元"

  fun source(s: app.ladder.quote.QuoteSource): String = if (s == app.ladder.quote.QuoteSource.FUGLE) "富果" else "證交所"

  /** 是不是今天收盤後的價（成交在 13:30 以後）；首頁、手錶的現價行與「距…」標籤看它換字。 */
  fun isClosingQuote(q: app.ladder.quote.Quote): Boolean = q.kind == app.ladder.quote.QuoteKind.TRADE && app.ladder.quote.IntradayQuote.isClosing(q.at)

  /** 現價卡那一行：盤中「盤中 91.80（富果 13:12）」，收盤後「今天收盤 92.10（富果）」。 */
  fun quoteLine(q: app.ladder.quote.Quote): String {
    if (isClosingQuote(q)) return "今天收盤${Fmt.NB}${Fmt.price(q.price)}（${source(q.source)}）"
    val kind = when (q.kind) {
      app.ladder.quote.QuoteKind.TRADE -> ""
      app.ladder.quote.QuoteKind.BEST_BID -> "最佳買價 "
      app.ladder.quote.QuoteKind.PREVIOUS_CLOSE -> "昨收 "
    }
    return "盤中${Fmt.NB}$kind${Fmt.price(q.price)}（${source(q.source)}${Fmt.NB}${q.at.atZone(app.ladder.quote.IntradayQuote.TAIPEI).format(HM)}）"
  }

  /** 「距盤中價」或收盤後的「距今天收盤」。 */
  fun quoteDistLabel(q: app.ladder.quote.Quote): String = if (isClosingQuote(q)) "距今天收盤" else "距盤中價"

  /** 進場卡開記成交表單時表單上方那一行：說清楚送出才會存期初。 */
  fun openingOnSaveNote(o: app.ladder.Opening): String = "送出後期初設成${Fmt.NB}${o.date.drop(5)}、預備金${Fmt.NB}${Fmt.wan(o.cash)}"

  fun kind(k: TradeKind): String = when (k) {
    TradeKind.ADD -> "加碼"
    TradeKind.CUT -> "減碼"
    TradeKind.CONTRIB_BUY -> "入金買進"
    TradeKind.DERISK -> "保護賣出"
    TradeKind.RESTORE -> "保護買回"
    TradeKind.MANUAL -> "自己決定"
  }

  fun side(s: Side): String = if (s == Side.BUY) "買" else "賣"

  fun action(a: Action): String = when (a) {
    Action.ADD -> "加碼"
    Action.CUT -> "減碼"
    Action.DERISK -> "保護賣出"
    Action.RESTORE -> "保護買回"
    Action.DEPOSIT -> "入金"
    Action.WITHDRAW -> "出金"
    Action.CONTRIB_BUY -> "入金買進"
  }

  fun tradeKindFor(a: Action): TradeKind = when (a) {
    Action.ADD -> TradeKind.ADD
    Action.CUT -> TradeKind.CUT
    Action.DERISK -> TradeKind.DERISK
    Action.RESTORE -> TradeKind.RESTORE
    Action.CONTRIB_BUY -> TradeKind.CONTRIB_BUY
    Action.DEPOSIT, Action.WITHDRAW -> TradeKind.MANUAL
  }

  fun guard(g: Guard): String = when (g) {
    Guard.NONE -> "不保護"
    Guard.BEAR_STOP -> "空頭停止加碼"
    Guard.BEAR_DERISK -> "空頭時降持股"
    Guard.FAST_STOP -> "20 日內跌 15% 後 60 天停止加碼"
    Guard.FAST_DERISK -> "20 日內跌 15% 後 60 天降持股"
    Guard.WEEKLY_STOP -> "跌破週 SMA52 停止加碼"
    Guard.WEEKLY_DERISK -> "跌破週 SMA52 降持股"
  }

  fun guardNote(g: Guard): String = when (g) {
    Guard.NONE -> "到價就照做，不看大盤"
    Guard.BEAR_STOP -> "預設：最差回撤較淺（−48%→−33%），年化少約 0.8 點"
    else -> "選項，實測沒過關"
  }

  private fun guardCondition(g: Guard): String = when (g) {
    Guard.NONE -> ""
    Guard.BEAR_STOP, Guard.BEAR_DERISK -> "收盤在 200 日均線下、均線下彎"
    Guard.FAST_STOP, Guard.FAST_DERISK -> "20 日內跌 15%，60 天內"
    Guard.WEEKLY_STOP, Guard.WEEKLY_DERISK -> "收盤在週 SMA52 下"
  }

  /** 保護卡的標題：沒觸發寫保護名稱，觸發中寫條件與後果。 */
  fun guardHeadline(g: Guard, active: Boolean, floorWeight: Double): String = when {
    !active -> "${guard(g)}：沒有觸發"
    g.derisk -> "觸發中：${guardCondition(g)} → 持股降到 ${Fmt.pct(floorWeight)}，到加碼價也不買"
    else -> "觸發中：${guardCondition(g)} → 到加碼價也不買，減碼照常"
  }

  fun sizeMode(m: SizeMode): String = when (m) {
    SizeMode.POS -> "庫存 %"
    SizeMode.EQ -> "總資產 %"
    SizeMode.CAP -> "起始資金 %（舊版）"
  }

  /** 三個選項的說明、看過全期的數字：照 docs/畫面.md〈正本文字與一致性規則〉抄，兩平台同一句。 */
  fun sizeModeNote(m: SizeMode): String = when (m) {
    SizeMode.POS -> "減碼賣現在股票的幾 %、加碼用現在預備金的幾 %，跟著部位大小走。看過全期：0050 年化 +9.1%、最差回撤 −32%。"
    SizeMode.EQ -> "每次買賣總資產的幾 %。看過全期：年化 +9.0%、最差回撤 −32%。"
    SizeMode.CAP -> "每次買賣起始資金的固定金額；帳戶變大後每次只動總資產 1～2%，持股幾乎不變。看過全期：年化 +9.2%、最差回撤 −33%。"
  }

  const val ADD_FRAC_NOTE = "庫存 %＝現在預備金的幾 %；其他兩種＝總資產或起始資金的幾 %。"
  const val CUT_FRAC_NOTE = "庫存 %＝現在股票的幾 %；其他兩種同上。"

  fun policy(p: ContribPolicy): String = when (p) {
    ContribPolicy.ALL_CASH -> "全部進預備金"
    ContribPolicy.SPLIT_INITIAL -> "照起始比例買"
    ContribPolicy.KEEP_WEIGHT -> "維持持股比例"
    ContribPolicy.GUARD_AWARE -> "保護中全進預備金"
  }

  fun policyNote(p: ContribPolicy): String = when (p) {
    ContribPolicy.ALL_CASH -> "新錢全部放預備金，等下次加碼"
    ContribPolicy.SPLIT_INITIAL -> "照模擬一開始先買的比例買一部分"
    ContribPolicy.KEEP_WEIGHT -> "預設：照入金前的持股比例買，入金後比例不變。四種實測分不出好壞，選最簡單的"
    ContribPolicy.GUARD_AWARE -> "保護中全進預備金，其餘照持股比例；最差回撤淺一點，每年少賺約 0.6～0.8 點"
  }

  fun syncError(e: SyncError): String = when (e) {
    is SyncError.NotConfigured -> "還沒填${e.missing}"
    SyncError.SignInRequired -> "請重新用 Google 登入"
    SyncError.GoogleCancelled -> "已取消登入"
    SyncError.NoGoogleAccount -> "這支手機上沒有 Google 帳號，請先到系統設定加入一個，再按「用 Google 登入」"
    is SyncError.GoogleUnavailable -> "Google 登入用不了，請確認 Google Play 服務是最新的（${e.code}）"
    SyncError.BadApiKey -> "Web API 金鑰不對"
    is SyncError.AccountRefused -> when (e.code) {
      "USER_DISABLED" -> "這個帳號被停用了"
      "TOO_MANY_ATTEMPTS_TRY_LATER" -> "試太多次了，等一下再試"
      "OPERATION_NOT_ALLOWED" -> "Firebase 主控台還沒開 Google 登入"
      "INVALID_IDP_RESPONSE" -> "Google 回的憑證 Firebase 不接受，請再登入一次"
      else -> "帳號被拒（${e.code}）"
    }
    is SyncError.PermissionDenied -> "Firestore 規則沒設好，或專案沒開 Firestore"
    SyncError.Unauthenticated -> "登入失效，請重新用 Google 登入"
    is SyncError.Network -> "連不上網路"
    is SyncError.Server -> "Firebase 錯誤 ${e.status}（${e.code}）"
    is SyncError.BadRemote -> "雲端那份讀不懂：${e.message}"
    SyncError.NoRemote -> "雲端還沒有資料"
    SyncError.Contended -> "雲端一直被別台改動"
  }

  const val SYNC_EXPLAIN = "登入同一個 Google 帳號的手機與電腦會自動同步同一份資料：打開 App、每 5 分鐘、你改了東西之後都會同步。兩台在同步之前都改過時，不會自動蓋掉，會請你選一份。"
  const val SYNC_SWITCH_NOTE = "打開 App、每 5 分鐘、改了東西之後自動同步；FinLab token 與富果金鑰也會一起同步"
  const val TOKEN_BACKUP_NOTE = "只管匯出檔與自動備份檔；Google 同步一律會帶金鑰"
  const val CONFLICT_LINE = "這台跟雲端都改過，選一份"

  /** 設定頁同步狀態列。[error] 為真時畫面用錯誤色。 */
  class SyncLine(val text: String, val error: Boolean)

  fun syncLine(syncOn: Boolean, state: SyncState, status: SyncStatus, conflict: Boolean, time: (java.time.Instant) -> String): SyncLine {
    if (conflict) return SyncLine(CONFLICT_LINE, false)
    if (status is SyncStatus.Failed) {
      val e = status.error
      return when (e) {
        SyncError.SignInRequired, SyncError.Unauthenticated -> SyncLine("請重新用 Google 登入", true)
        is SyncError.Network, is SyncError.Server, is SyncError.PermissionDenied, is SyncError.BadRemote, SyncError.NoRemote, SyncError.Contended ->
          SyncLine("自動同步失敗：${syncError(e)}，會再試", true)
        else -> SyncLine(syncError(e), true)
      }
    }
    if (!syncOn) return SyncLine("同步已關閉", false)
    val last = state.lastSyncAt.takeIf { it.isNotEmpty() }?.let { runCatching { java.time.Instant.parse(it) }.getOrNull() }
      ?: return SyncLine("自動同步中，還沒搬過資料", false)
    val dir = when (state.lastDirection) {
      SyncDirection.UP -> "（這台→雲端）"
      SyncDirection.DOWN -> "（雲端→這台）"
      null -> ""
    }
    return SyncLine("自動同步中，上次 ${time(last)}$dir", false)
  }

  fun updateError(e: UpdateError): String = when (e) {
    UpdateError.NotConfigured -> "這個版本還沒內建發行公鑰"
    is UpdateError.Network -> "連不上 GitHub"
    is UpdateError.HostNotAllowed -> "下載網址不在允許的網站：${e.origin}"
    is UpdateError.Malformed -> "發行資料格式不對（${e.what}）"
    UpdateError.BadSignature -> "簽章對不上，不安裝"
    is UpdateError.TagMismatch -> "版本標籤不一致（${e.tag}／${e.version}）"
    UpdateError.NoAndroidAsset -> "這一版沒有 Android 安裝檔"
    is UpdateError.SizeMismatch, UpdateError.HashMismatch -> "下載的檔不完整，請再試一次"
  }

  const val RULES_ABOUT =
    "參考價＝策略上一次訊號那天的收盤（規則從起始日回放，第一天用開盤價買進起始比例，其餘是預備金）。" +
      "收盤在參考價 ×（1−跌幾 %）以下 → 隔天開盤加碼，用掉預備金的一部分；" +
      "收盤在參考價 ×（1＋漲幾 %）以上 → 隔天開盤減碼，賣掉股票的一部分。每次成交後參考價改成那天收盤。" +
      "崩盤保護（預設「空頭停止加碼」）：收盤在 SMA200 下、而且 SMA200 比 20 天前低時，到了加碼價也不買；減碼照常。" +
      "訊號一律用收盤判斷，盤中跌破不算。"

  const val EVIDENCE =
    "不偷看未來的驗證（2026-11-29）：跟一直抱著比，每年少 6～8 點；跟同風險的固定比例再平衡比，固定用這組預設略好（SPY 每年約 +0.4 點）、" +
      "每年重調參數就分不出來；所以固定用這組規則、不要重調參數。" +
      "（參考，看過全期資料：0050 2008 起每月一個起點各抱 10 年，預設年化 +9.1%／平均回撤 −17%／最差 −32%，一直抱著 +12.8%／−32%／−52%。" +
      "2026-11 六週跌 27% 的急殺，保護沒觸發。）"

  const val ACCOUNT_FOOTNOTE =
    "加碼價、減碼價預設從策略的參考價算：規則從 2008-01-01 回放到今天、最後一次訊號那天的收盤（跟 TradingView 版、研究一致），不是你的成交價。" +
      "帳戶只決定買賣幾股。要改成用你的成交價，到設定〈規則〉切換；那個模式下自己決定的成交不改參考價。"
}
