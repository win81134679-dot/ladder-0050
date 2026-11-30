package app.ladder.ui

import app.ladder.Bar
import app.ladder.backup.BackupService
import app.ladder.backup.BackupStatus
import app.ladder.backup.DirectoryFolder
import app.ladder.backup.LocalFileBackup
import app.ladder.data.MarketSnapshot
import app.ladder.data.SignedUrl
import app.ladder.quote.Quote
import app.ladder.store.Store
import app.ladder.sync.AutoSync
import app.ladder.sync.FirebaseSync
import app.ladder.testing.MutableClock
import app.ladder.testing.newStore
import app.ladder.update.UpdateChecker
import app.ladder.update.UpdateResult
import java.io.File
import java.nio.file.Files
import java.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** 0050 的 ADJ 日 K（docs/vectors），真實價照 2026-11-27 收盤 92.40 換算，讓畫面上的數字跟 TV 面板同一個量級。 */
object ShotBars {
  const val LAST_CLOSE = 92.40

  val bars: List<Bar> by lazy {
    val text = javaClass.getResourceAsStream("/bars_0050_adj.json")!!.readBytes().toString(Charsets.UTF_8)
    val raw = Json.parseToJsonElement(text).jsonObject["bars"]!!.jsonArray.map {
      val o = it.jsonObject
      Bar(o["date"]!!.jsonPrimitive.content, o["open"]!!.jsonPrimitive.double, o["close"]!!.jsonPrimitive.double)
    }
    val k = LAST_CLOSE / raw.last().close
    raw.map { it.copy(rawClose = it.close * k) }
  }
}

class FakeMarket(var snapshot: MarketSnapshot?) : MarketSource {
  var refreshes = 0

  override fun cached(): MarketSnapshot? = snapshot

  override fun refresh(): MarketSnapshot {
    refreshes++
    return snapshot ?: error("沒有假資料")
  }

  override fun clear() {}

  override fun probe(): SignedUrl = SignedUrl("https://example.invalid", 143.0, 5000.0, "vip_m", "")
}

fun snapshotOf(bars: List<Bar>, updatedAt: String = "2026-11-27T09:02:00Z") =
  MarketSnapshot("0050", bars, updatedAt, 143.0, 5000.0, 640_000)

/** 一個不連網的畫面模型：Store 在暫存資料夾、協程立刻在呼叫端跑、時鐘固定。 */
class ShotEnv(
  val clock: MutableClock = MutableClock(Instant.parse("2026-11-27T09:05:00Z")),
  bars: List<Bar>? = ShotBars.bars,
  var quote: Quote? = null,
  googleClientId: String = "demo.apps.googleusercontent.com",
) {
  var quoteCalls = 0
  val dir: File = Files.createTempDirectory("ladder-ui").toFile()
  val store: Store = newStore(File(dir, "store"), clock)
  val market = FakeMarket(bars?.let { snapshotOf(it) })
  private val backupStore = LocalFileBackup(DirectoryFolder(File(dir, "backup"), "下載/0050加減碼"))
  private val scope = CoroutineScope(Dispatchers.Unconfined)
  private val sync = FirebaseSync(store, backupStore, defaultProjectId = "demo-project", defaultApiKey = "demo-key", googleWebClientId = googleClientId, clock = clock)

  val model = AppModel(
    store = store,
    backup = BackupService(store, backupStore),
    backupLocation = backupStore.describe(),
    backupStatus = MutableStateFlow<BackupStatus>(BackupStatus.Written(clock(), backupStore.describe())),
    sync = sync,
    autoSync = AutoSync(store, sync, scope),
    updates = UpdateChecker(File(dir, "cache"), { null }, { }, publicKeyHex = ""),
    latestUpdate = MutableStateFlow<UpdateResult?>(null),
    market = market,
    quoteSource = {
      quoteCalls++
      quote
    },
    scope = scope,
    versionName = "0.1.0",
    builtInFirebase = true,
    updateRepo = "win81134679-dot/ladder-0050",
    nextScheduled = { Instant.parse("2026-11-30T09:00:00Z") },
    clock = clock,
  )
}
