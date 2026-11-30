package app.ladder

import android.app.Application
import androidx.work.WorkManager
import app.ladder.backup.AutoBackup
import app.ladder.backup.BackupService
import app.ladder.backup.BackupStore
import app.ladder.backup.LocalFileBackup
import app.ladder.backup.MediaStoreFolder
import app.ladder.data.FetchedColumn
import app.ladder.data.FinLabApi
import app.ladder.data.FinLabClient
import app.ladder.data.FinLabTable
import app.ladder.data.MarketRepo
import app.ladder.engine.Engine
import app.ladder.engine.Ledger
import app.ladder.quote.IntradayQuote
import app.ladder.quote.Quote
import app.ladder.store.KeystoreSecretBox
import app.ladder.store.Store
import app.ladder.sync.AutoSync
import app.ladder.sync.FirebaseSync
import app.ladder.ui.AppModel
import app.ladder.ui.MarketSource
import app.ladder.ui.plan
import app.ladder.update.UpdateChecker
import app.ladder.update.UpdateResult
import app.ladder.watch.PlayWatchData
import app.ladder.watch.WatchData
import app.ladder.watch.WatchPublisher
import app.ladder.watch.WatchSummaries
import app.ladder.watch.WatchSync
import app.ladder.watchlink.WatchSummary
import app.ladder.work.DailyUpdate
import app.ladder.work.DepositReminderScheduler
import app.ladder.work.Notifier
import app.ladder.work.PreCloseCheck
import app.ladder.work.Scheduler
import java.io.File
import java.time.Instant
import java.time.LocalTime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/** 非畫面層的單例都在這裡建；畫面用 `(context.applicationContext as LadderApp).store` 之類取用。 */
class LadderApp : Application() {
  /** 背景工作（備份、同步、網路）用；畫面自己的協程用 lifecycle scope。 */
  val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

  val store: Store by lazy { Store(File(filesDir, "store"), KeystoreSecretBox()) }
  val backupStore: BackupStore by lazy { LocalFileBackup(MediaStoreFolder(contentResolver)) }
  val backup: BackupService by lazy { BackupService(store, backupStore) { p -> cachedBars()?.let { Ledger.position(p.opening, p.trades, p.cashMoves, p.rules, it) } } }
  val autoBackup: AutoBackup by lazy { AutoBackup(store, backupStore, appScope) }
  val sync: FirebaseSync by lazy { FirebaseSync(store, backupStore) }
  val autoSync: AutoSync by lazy { AutoSync(store, sync, appScope) }
  val quote: IntradayQuote by lazy { IntradayQuote(fugleKey = { store.settings.value.fugleApiKey }) }
  val notifier: Notifier by lazy { Notifier(this) }
  val scheduler: Scheduler by lazy { Scheduler(WorkManager.getInstance(this)) }
  val depositReminder: DepositReminderScheduler by lazy { DepositReminderScheduler(WorkManager.getInstance(this)) }
  val updates: UpdateChecker by lazy { UpdateChecker(cacheDir, { store.updateCheckedAt.value }, store::markUpdateChecked) }
  val watchData: WatchData by lazy { PlayWatchData(this) }
  val watch: WatchSync by lazy { WatchSync(WatchPublisher(watchData), ::cachedBars, ::watchSummary) }

  private val _latestUpdate = MutableStateFlow<UpdateResult?>(null)

  /** 啟動時自動檢查的結果（24 小時內查過就一直是 null）；設定頁「檢查更新」直接呼叫 [updates]。 */
  val latestUpdate: StateFlow<UpdateResult?> = _latestUpdate.asStateFlow()

  val marketFile: File get() = File(filesDir, "market.json")

  /** 抓資料要 token；token 空白時 FinLabClient 丟 IllegalArgumentException。 */
  fun marketRepo(): MarketRepo = MarketRepo(FinLabClient(store.settings.value.finlabToken), marketFile)

  /** 只讀快取，不連網；沒有快取或快取壞了回 null。 */
  fun cachedBars(): List<Bar>? = runCatching { MarketRepo(NoNetwork, marketFile).load()?.bars }.getOrNull()

  /** 首頁、通知共用：真實帳戶由期初＋成交簿推導（全空就是模擬帳戶）。成交簿有誤丟 LedgerException。 */
  fun nextStep(bars: List<Bar>): NextStep {
    val rules = store.rules.value
    val account = Ledger.position(store.opening.value, store.trades.value, store.cashMoves.value, rules, bars).account()
    return Engine.nextStep(bars, rules, store.sim.value, account)
  }

  private val market = object : MarketSource {
    override fun cached() = runCatching { MarketRepo(NoNetwork, marketFile).load() }.getOrNull()
    override fun refresh() = marketRepo().refresh()
    override fun clear() {
      marketFile.delete()
    }
    override fun probe() = FinLabClient(store.settings.value.finlabToken).signedUrl(FinLabTable.ADJ_CLOSE)
  }

  /** 畫面共用的一份（Activity 重建時狀態還在）。 */
  val uiModel: AppModel by lazy {
    AppModel(
      store = store,
      backup = backup,
      backupLocation = backupStore.describe(),
      backupStatus = autoBackup.status,
      sync = sync,
      autoSync = autoSync,
      updates = updates,
      latestUpdate = latestUpdate,
      market = market,
      quoteSource = quote::fetch,
      scope = appScope,
      versionName = BuildConfig.VERSION_NAME,
      builtInFirebase = BuildConfig.FIREBASE_PROJECT_ID.isNotEmpty() && BuildConfig.FIREBASE_API_KEY.isNotEmpty(),
      updateRepo = BuildConfig.UPDATE_REPO,
      nextScheduled = ::nextScheduledUpdate,
    )
  }

  private fun nextScheduledUpdate(): Instant? {
    val s = store.settings.value
    if (!s.dailyUpdate) return null
    val t = runCatching { LocalTime.of(s.updateHour, s.updateMinute) }.getOrNull() ?: return null
    return Scheduler.nextWeekdayAt(Instant.now(), t).toInstant()
  }

  /** 手錶那份＝首頁同一個 plan()；成交簿有誤時 plan() 自己退回試算，算不出來就不推。 */
  private fun watchSummary(bars: List<Bar>, quote: Quote?, now: Instant): WatchSummary? = runCatching {
    val rules = store.rules.value
    val p = plan(bars, rules, store.sim.value, store.opening.value, store.trades.value, store.cashMoves.value)
    WatchSummaries.build(p, rules, bars.last(), quote, now)
  }.getOrNull()

  fun dailyUpdate(): DailyUpdate =
    DailyUpdate({ store.settings.value }, { marketRepo().refresh() }, ::nextStep, notifier, quote::latestTradeDate, syncFirst = { autoSync.syncIfEnabled() })

  fun preCloseCheck(): PreCloseCheck = PreCloseCheck({ store.settings.value }, ::cachedBars, ::nextStep, quote::fetch, notifier)

  override fun onCreate() {
    super.onCreate()
    notifier.createChannels()
    autoBackup.start()
    autoSync.start()
    appScope.launch {
      store.settings
        .map { listOf(it.dailyUpdate, it.updateHour, it.updateMinute, it.notifyPreClose, it.preCloseTimes) }
        .distinctUntilChanged()
        .collect { runCatching { scheduler.apply(store.settings.value) } }
    }
    appScope.launch {
      store.settings
        .map { listOf(it.depositReminder, it.depositReminderDay) }
        .distinctUntilChanged()
        .collect { runCatching { depositReminder.apply(store.settings.value) } }
    }
    appScope.launch { uiModel.quote.collect { watch.offerQuote(it.quote) } }
    // 首頁重算的每個來源（記帳、同步套用、改規則、抓到行情、盤中價）變了就推一次；連續變動只推最後那次。
    val homeInputs: List<Flow<Any?>> = listOf(store.rules, store.sim, store.opening, store.trades, store.cashMoves, uiModel.snapshot, watch.quote)
    appScope.launch {
      combine(homeInputs) { it.toList() }.collectLatest {
        delay(WATCH_SETTLE_MS)
        runCatching { watch.push() }
      }
    }
    appScope.launch { runCatching { scheduler.applyWatch(watchData.hasWatch()) } }
    if (store.settings.value.autoCheckUpdate) {
      appScope.launch { _latestUpdate.value = updates.checkIfDue() }
    }
  }

  private companion object {
    const val WATCH_SETTLE_MS = 500L
  }

  private object NoNetwork : FinLabApi {
    override fun fetchColumn(table: FinLabTable, column: String): FetchedColumn = throw IllegalStateException("只讀快取")
  }
}
