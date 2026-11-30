package app.ladder.ui

import app.ladder.Action
import app.ladder.Bar
import app.ladder.CashMove
import app.ladder.ContribPolicy
import app.ladder.NextStep
import app.ladder.Account
import app.ladder.Opening
import app.ladder.Position
import app.ladder.RefMode
import app.ladder.Rules
import app.ladder.SimResult
import app.ladder.SimSetup
import app.ladder.Trade
import app.ladder.TradeKind
import app.ladder.backup.BackupService
import app.ladder.backup.BackupStatus
import app.ladder.data.FinLabException
import app.ladder.data.MarketSnapshot
import app.ladder.data.SignedUrl
import app.ladder.engine.Engine
import app.ladder.engine.Ledger
import app.ladder.engine.LedgerException
import app.ladder.quote.IntradayQuote
import app.ladder.quote.Quote
import app.ladder.store.Store
import app.ladder.sync.AutoSync
import app.ladder.sync.FirebaseSync
import app.ladder.update.UpdateChecker
import app.ladder.update.UpdateResult
import java.io.IOException
import java.net.UnknownHostException
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import kotlin.math.roundToLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** 行情從哪來：正式版是 MarketRepo＋FinLab，測試換成固定資料。網路函式都是同步的。 */
interface MarketSource {
  fun cached(): MarketSnapshot?
  fun refresh(): MarketSnapshot
  fun clear()
  fun probe(): SignedUrl
}

sealed interface RefreshState {
  data object Idle : RefreshState
  data object Running : RefreshState
  /** 抓成功但最新一天不是今天（FinLab 還沒出今天的資料）。 */
  data class Stale(val message: String) : RefreshState
  data class Failed(val message: String) : RefreshState
}

data class QuoteState(val quote: Quote? = null, val error: String? = null)

/**
 * 畫面的入口：非畫面層的單例＋行情與盤中價這兩個畫面自己要的狀態。網路一律丟到 [scope]（正式版是 IO）。
 * 畫面不直接碰 LadderApp，測試才能用假的 [MarketSource] 與 [quoteSource] 驅動整頁。
 */
class AppModel(
  val store: Store,
  val backup: BackupService,
  val backupLocation: String,
  val backupStatus: StateFlow<BackupStatus>,
  val sync: FirebaseSync,
  val autoSync: AutoSync,
  val updates: UpdateChecker,
  val latestUpdate: StateFlow<UpdateResult?>,
  private val market: MarketSource,
  private val quoteSource: () -> Quote?,
  val scope: CoroutineScope,
  val versionName: String,
  val builtInFirebase: Boolean,
  val updateRepo: String,
  /** 下次每日排程的時間，給資料列顯示；排程關掉時是 null。 */
  val nextScheduled: () -> Instant?,
  val clock: () -> Instant = Instant::now,
) {
  private val _snapshot = MutableStateFlow<MarketSnapshot?>(null)
  val snapshot: StateFlow<MarketSnapshot?> = _snapshot.asStateFlow()

  private val _loaded = MutableStateFlow(false)
  val loaded: StateFlow<Boolean> = _loaded.asStateFlow()

  private val _refresh = MutableStateFlow<RefreshState>(RefreshState.Idle)
  val refreshState: StateFlow<RefreshState> = _refresh.asStateFlow()

  private val _quote = MutableStateFlow(QuoteState())
  val quote: StateFlow<QuoteState> = _quote.asStateFlow()

  private val _conflictOpen = MutableStateFlow(false)

  /** 設定頁按了「選一份」：這時才跳比對對話框（衝突本身在 [AutoSync.pendingConflict]，不在背景跳）。 */
  val conflictOpen: StateFlow<Boolean> = _conflictOpen.asStateFlow()

  init {
    scope.launch {
      _snapshot.value = runCatching { market.cached() }.getOrNull()
      _loaded.value = true
    }
  }

  fun refresh(clearCache: Boolean = false) {
    if (_refresh.value == RefreshState.Running) return
    _refresh.value = RefreshState.Running
    scope.launch {
      _refresh.value = try {
        if (clearCache) market.clear()
        val snap = market.refresh()
        _snapshot.value = snap
        staleNote(snap)?.let { RefreshState.Stale(it) } ?: RefreshState.Idle
      } catch (e: Exception) {
        RefreshState.Failed(fetchReason(e))
      }
    }
    refreshQuote()
  }

  /**
   * 盤中每次都問；收盤後（13:35 以後）到 FinLab 出今天那根之前，問到一次今天的收盤價就停（不會再變；假日問到的是上個交易日，也停）。
   * 開盤前、週末、日 K 已經有今天這一根時把舊價清掉、不打 API。
   */
  fun refreshQuote() {
    val now = clock()
    val today = now.atZone(IntradayQuote.TAIPEI).toLocalDate()
    val haveTodayBar = _snapshot.value?.bars?.lastOrNull()?.date == today.toString()
    if (!IntradayQuote.inQuoteWindow(now) || haveTodayBar) {
      _quote.value = QuoteState()
      return
    }
    val afterClose = !IntradayQuote.inMarketWindow(now)
    if (afterClose && closingAsked == today) return
    scope.launch {
      _quote.value = try {
        QuoteState(quoteSource()).also { if (afterClose && it.quote != null) closingAsked = today }
      } catch (e: Exception) {
        QuoteState(error = "盤中價抓不到")
      }
    }
  }

  /** 收盤後已經問到價的那一天。 */
  private var closingAsked: LocalDate? = null

  /**
   * 前景才跑：呼叫端放在 RESUMED 生命週期裡，離開前景協程就被取消，背景不抓。一進來先抓一次，之後每 [periodMs] 抓一次；
   * 盤中時段以外 [refreshQuote] 不打 API，只是把舊價清掉。
   */
  suspend fun pollQuote(periodMs: Long = QUOTE_POLL_MS) {
    while (true) {
      refreshQuote()
      delay(periodMs)
    }
  }

  /** 設定頁「測試連線」。 */
  suspend fun probeFinLab(): String = try {
    val s = market.probe()
    val plan = s.role.ifBlank { "未知方案" }
    val quota = if (s.quotaUsedMb != null && s.limitMb != null) "，今日配額 ${Fmt.money(s.quotaUsedMb)}／${Fmt.money(s.limitMb)} MB" else ""
    "連線成功：方案 $plan$quota"
  } catch (e: Exception) {
    fetchReason(e)
  }

  fun openConflict(open: Boolean) {
    _conflictOpen.value = open
  }

  private fun staleNote(snap: MarketSnapshot): String? {
    val now = clock().atZone(IntradayQuote.TAIPEI)
    val today = now.toLocalDate()
    if (now.dayOfWeek == DayOfWeek.SATURDAY || now.dayOfWeek == DayOfWeek.SUNDAY) return null
    val last = LocalDate.parse(snap.bars.last().date)
    if (!last.isBefore(today)) return null
    val s = store.settings.value
    return "今天還沒出資料，${"%02d:%02d".format(s.updateHour, s.updateMinute)} 再試"
  }

  companion object {
    const val QUOTE_POLL_MS = 60_000L

    /** 錯誤只取類型與狀態碼，不帶原文（原文可能夾著網址參數）。 */
    fun fetchReason(e: Exception): String = when (e) {
      is IllegalArgumentException -> "還沒填 FinLab token"
      is FinLabException -> when {
        e.status == 401 || e.status == 403 -> "token 無效"
        e.status != null -> "FinLab 回 HTTP ${e.status}"
        else -> "token 無效或今日配額用完"
      }
      is UnknownHostException -> "連不上網路"
      is IOException -> "網路中斷，再試一次"
      else -> "抓資料失敗（${e::class.java.simpleName}）"
    }
  }
}

/** 現價卡那一行的來源：[signal]＝策略最後一次訊號（參考價用訊號收盤時），否則是你記的上次成交。 */
data class LastFill(val price: Double, val date: String, val label: String, val signal: Boolean = false)

/**
 * 首頁要的全部東西。帳戶沒填就是「今天進場」的試算（[NextStep.entry]）；成交簿有誤（例如匯入了賣超過的成交）時退回試算，並把原因放在 [ledgerError]。
 * [sim] 是策略從起始日回放的結果：參考價與「上次訊號」都來自它。
 */
data class Plan(
  val step: NextStep,
  val real: Boolean,
  val position: Position?,
  val sim: SimResult?,
  val last: LastFill?,
  val ledgerError: String?,
)

private val refKinds = setOf(TradeKind.ADD, TradeKind.CUT, TradeKind.DERISK, TradeKind.RESTORE)
private val signalActions = setOf(Action.ADD, Action.CUT, Action.DERISK, Action.RESTORE)

fun plan(bars: List<Bar>, rules: Rules, sim: SimSetup, opening: Opening, trades: List<Trade>, moves: List<CashMove>): Plan {
  var error: String? = null
  val pos = try {
    Ledger.position(opening, trades, moves, rules, bars)
  } catch (e: LedgerException) {
    error = e.message
    null
  }
  val account = pos?.account()
  val real = account != null && account.isSet
  val r = Engine.simulate(bars, LocalDate.parse(sim.startDate), rules, sim)
  val step = Engine.nextStep(bars, rules, sim, if (real) account!! else Account0, r)
  val signalLast = {
    val k = bars.last().scaleTo(bars.last())
    r.fills.lastOrNull { it.action in signalActions }?.let { LastFill(it.signalClose * k, it.date, Texts.action(it.action), signal = true) }
  }
  if (real) {
    val lastRef = trades.lastOrNull { it.kind in refKinds }
    val last = when {
      rules.refMode == RefMode.SIGNAL_CLOSE -> signalLast()
      lastRef != null -> LastFill(pos!!.refPrice, lastRef.signalDate.ifEmpty { lastRef.date }, Texts.kind(lastRef.kind))
      trades.isNotEmpty() -> LastFill(pos!!.refPrice, pos.refDate, Texts.kind(trades.first().kind))
      else -> LastFill(step.refPrice, opening.date, "期初")
    }
    return Plan(step, true, pos, r, last, null)
  }
  return Plan(step, false, pos, r, signalLast(), error)
}

private val Account0 = Account()

/** 估「現在部位」用的 (股數, 預備金)：真實帳戶是持倉，沒填帳戶時是進場試算那一組；都沒有回 null。 */
fun Plan.holdings(): Pair<Double, Double>? =
  if (real && position != null) position.shares to position.cash else step.entry?.let { it.shares.toDouble() to it.cashLeft }

/** 入金分配的預覽：照政策買多少股（四捨五入到 1 股）、預估手續費 [fee]，其餘 [toCash]＝金額−股數×收盤−預估費進預備金。 */
data class DepositSplit(val shares: Long, val buyAmount: Double, val fee: Double, val toCash: Double, val weight: Double)

/**
 * [weight] 是入金前的真實持股比例；帳戶還是空的（沒股票也沒預備金）就用模擬的起始比例，
 * 不然第一筆入金在「維持持股比例」下永遠一股都不買。
 */
fun depositSplit(amount: Double, policy: ContribPolicy, weight: Double, initialWeight: Double, guardActive: Boolean, close: Double, rules: Rules): DepositSplit {
  val frac = when (policy) {
    ContribPolicy.ALL_CASH -> 0.0
    ContribPolicy.SPLIT_INITIAL -> initialWeight
    ContribPolicy.KEEP_WEIGHT -> weight
    ContribPolicy.GUARD_AWARE -> if (guardActive) 0.0 else weight
  }
  var shares = if (close > 0 && amount > 0) (amount * frac / close).roundToLong().coerceAtLeast(0) else 0L
  // 股數×收盤加預估手續費不能超過這次入金，不然預備金會變負。
  while (shares > 0 && shares * close + Ledger.estFee(shares * close, rules) > amount) shares -= 1
  val buy = shares * close
  val fee = if (shares > 0) Ledger.estFee(buy, rules) else 0.0
  return DepositSplit(shares, buy, fee, amount - buy - fee, weight)
}

fun weightOf(pos: Position, close: Double): Double {
  val v = pos.shares * close
  val e = v + pos.cash
  return if (e > 0) v / e else 0.0
}
