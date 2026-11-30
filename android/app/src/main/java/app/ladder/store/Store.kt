package app.ladder.store

import app.ladder.AppSettings
import app.ladder.BackupPayload
import app.ladder.CashMove
import app.ladder.Opening
import app.ladder.PendingBuy
import app.ladder.Rules
import app.ladder.SimSetup
import app.ladder.Trade
import java.io.File
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.descriptors.elementNames
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject

/** 誰改的：本機操作、匯入、雲端同步。自動上傳只看 LOCAL／IMPORT，不然套用雲端那份又會被傳回去。 */
enum class ChangeOrigin { LOCAL, IMPORT, SYNC }

@Serializable
enum class SyncDirection { UP, DOWN }

/** Firebase 的登入狀態與上次同步。[email] 記住 session 屬於哪個帳號，換帳號就作廢 refresh token。 */
@Serializable
data class SyncState(
  val email: String = "",
  val uid: String = "",
  val lastSyncAt: String = "",
  val lastDirection: SyncDirection? = null,
  /** 上次這台同步成功時雲端文件的 updateTime（Firestore 伺服器時間字串）；只在本機，不進備份、不進雲端。 */
  val syncBase: String = "",
  /** [syncBase] 是哪個 uid 的文件；換帳號時舊的 base 不能拿來比。 */
  val baseUid: String = "",
  /** 上次同步之後，這台的內容有沒有被使用者改過（套用雲端那份不算）。 */
  val dirty: Boolean = false,
)

/**
 * App 狀態的唯一擁有者。內容（設定、規則、模擬、期初、成交簿、入出金）每項一個 [StateFlow]；
 * 真實帳戶的持倉不存，由 `engine.Ledger` 從 opening＋trades＋cashMoves 推導。
 * 內容有變才寫檔並通知 [addOnChanged] 的監聽者（自動備份、自動同步掛在這裡）；設成同一個值什麼都不做。
 * 寫檔是同步的（檔案不到 10 KB）；祕密另外加密存在 secrets.bin。
 */
class Store(
  private val dir: File,
  private val secrets: SecretBox,
  private val clock: () -> Instant = Instant::now,
) {
  private val lock = Any()
  private val stateFile = File(dir, "state.json")
  private val secretFile = File(dir, "secrets.bin")
  private val listeners = CopyOnWriteArrayList<(ChangeOrigin) -> Unit>()

  private val loaded: StoreFile
  private var secretValues: Secrets

  /** secrets.bin 裡有現在的欄位以外的東西＝舊版（Email／密碼登入）留下的；密碼清掉，舊登入也作廢，要重新用 Google 登入。 */
  private val legacySecrets: Boolean

  /** 讀檔失敗時的說明（壞檔已另存成 state.corrupt.json，改用預設值）；正常是 null。 */
  val loadProblem: String?

  init {
    dir.mkdirs()
    var problem: String? = null
    loaded = if (stateFile.isFile) {
      try {
        JSON.decodeFromString<StoreFile>(stateFile.readText(Charsets.UTF_8))
      } catch (e: SerializationException) {
        problem = "設定檔壞掉，已另存 state.corrupt.json 並改用預設值"
        stateFile.copyTo(File(dir, "state.corrupt.json"), overwrite = true)
        StoreFile()
      } catch (e: IllegalArgumentException) {
        problem = "設定檔壞掉，已另存 state.corrupt.json 並改用預設值"
        stateFile.copyTo(File(dir, "state.corrupt.json"), overwrite = true)
        StoreFile()
      }
    } else {
      StoreFile()
    }
    loadProblem = problem
    val read = readSecrets()
    secretValues = read.secrets
    legacySecrets = read.hadUnknownKeys
  }

  private val _settings = MutableStateFlow(if (legacySecrets) loaded.settings.copy(firebaseEmail = "") else loaded.settings)
  val settings: StateFlow<AppSettings> = _settings.asStateFlow()

  private val _rules = MutableStateFlow(loaded.rules)
  val rules: StateFlow<Rules> = _rules.asStateFlow()

  private val _sim = MutableStateFlow(loaded.sim)
  val sim: StateFlow<SimSetup> = _sim.asStateFlow()

  private val _opening = MutableStateFlow(loaded.opening)
  val opening: StateFlow<Opening> = _opening.asStateFlow()

  private val _trades = MutableStateFlow(loaded.trades)
  val trades: StateFlow<List<Trade>> = _trades.asStateFlow()

  private val _cashMoves = MutableStateFlow(loaded.cashMoves)
  val cashMoves: StateFlow<List<CashMove>> = _cashMoves.asStateFlow()

  private val _pendingBuys = MutableStateFlow(loaded.pendingBuys)

  /** 入金後還沒買的部分；跟成交簿一樣是內容，進備份、會同步。 */
  val pendingBuys: StateFlow<List<PendingBuy>> = _pendingBuys.asStateFlow()

  private val _contentUpdatedAt = MutableStateFlow(loaded.contentUpdatedAt.toInstantOrNull() ?: Instant.EPOCH)

  /** 內容最後一次改動的時間（毫秒精度，Firestore 只存到微秒，比較時不會因截斷而誤判）。 */
  val contentUpdatedAt: StateFlow<Instant> = _contentUpdatedAt.asStateFlow()

  private val _sync = MutableStateFlow(if (legacySecrets) loaded.sync.copy(email = "", uid = "") else loaded.sync)
  val sync: StateFlow<SyncState> = _sync.asStateFlow()

  private val _signedIn = MutableStateFlow(secretValues.refreshToken.isNotEmpty())

  /** 有 Firebase 的 refresh token＝已用 Google 登入。顯示的 email 看 [sync]。 */
  val signedIn: StateFlow<Boolean> = _signedIn.asStateFlow()

  private val changeSeq = java.util.concurrent.atomic.AtomicLong()

  /** 每次使用者改內容加一；同步用它判斷「上傳或套用的期間，使用者又改了沒有」。 */
  fun changeCount(): Long = changeSeq.get()

  /** 期初、成交、入出金任何一樣有東西：這台不是剛裝好的空機器。 */
  fun hasUserContent(): Boolean = opening.value != Opening() || trades.value.isNotEmpty() || cashMoves.value.isNotEmpty()

  private val _updateCheckedAt = MutableStateFlow(loaded.updateCheckedAt.toInstantOrNull())
  val updateCheckedAt: StateFlow<Instant?> = _updateCheckedAt.asStateFlow()

  init {
    if (legacySecrets) {
      writeSecrets()
      persist()
    }
  }

  /** 回傳的函式用來取消監聽。監聽者在改動的執行緒上被呼叫，要做久的事自己丟到別的執行緒。 */
  fun addOnChanged(listener: (ChangeOrigin) -> Unit): () -> Unit {
    listeners += listener
    return { listeners -= listener }
  }

  fun updateSettings(change: (AppSettings) -> AppSettings) = mutate { _settings.set(change(it.settings)) }

  fun setRules(rules: Rules) = mutate { _rules.set(rules) }

  fun resetRules() = setRules(Rules())

  fun setSim(sim: SimSetup) = mutate { _sim.set(sim) }

  fun setOpening(opening: Opening) = mutate { _opening.set(opening) }

  fun newTradeId(): String = UUID.randomUUID().toString()

  /** 同 id 就取代，沒有就加在後面；成交簿依日期排序（同一天保持輸入順序）。 */
  fun upsertTrade(trade: Trade) = mutate { putTrade(it, trade) }

  /** 首頁進場卡送出成交：期初與第一筆成交同一次 mutate 存，不會只存一半（也只推一次同步）。 */
  fun recordEntry(opening: Opening, trade: Trade) = mutate {
    _opening.set(opening)
    putTrade(it, trade)
  }

  private fun putTrade(snapshot: Snapshot, trade: Trade) {
    val list = snapshot.trades
    val i = list.indexOfFirst { t -> t.id == trade.id }
    val next = if (i >= 0) list.toMutableList().also { l -> l[i] = trade } else list + trade
    _trades.set(next.sortedBy { t -> t.date })
  }

  /** 回傳被刪掉的那筆（給「復原」用），沒有這個 id 就是 null。 */
  fun deleteTrade(id: String): Trade? {
    var removed: Trade? = null
    mutate {
      removed = it.trades.firstOrNull { t -> t.id == id }
      _trades.set(it.trades.filter { t -> t.id != id })
    }
    return removed
  }

  fun addCashMove(move: CashMove) = mutate { _cashMoves.set((it.cashMoves + move).sortedBy { m -> m.date }) }

  /** 刪掉第一筆內容完全相同的入出金（CashMove 沒有 id）；回傳有沒有刪到。 */
  fun removeCashMove(move: CashMove): Boolean {
    var hit = false
    mutate {
      val i = it.cashMoves.indexOf(move)
      hit = i >= 0
      if (hit) _cashMoves.set(it.cashMoves.toMutableList().also { l -> l.removeAt(i) })
    }
    return hit
  }

  fun addPendingBuy(buy: PendingBuy) = mutate { _pendingBuys.set(it.pendingBuys + buy) }

  fun removePendingBuy(id: String) = mutate { _pendingBuys.set(it.pendingBuys.filter { b -> b.id != id }) }

  /**
   * 要寫出去的那份。匯出檔與自動備份檔在 `includeTokenInBackup` 關掉時把 FinLab token 與富果金鑰清空；
   * [forCloud] 的（Google 同步）一律帶金鑰。Firebase 的 refresh token 本來就不在內容裡。
   */
  fun toBackup(exportedAt: Instant = clock(), forCloud: Boolean = false): BackupPayload {
    val s = settings.value
    val out = if (s.includeTokenInBackup || forCloud) s else s.copy(finlabToken = "", fugleApiKey = "")
    return BackupPayload(
      exportedAt = exportedAt.toString(),
      settings = out,
      rules = rules.value,
      sim = sim.value,
      opening = opening.value,
      trades = trades.value,
      cashMoves = cashMoves.value,
      pendingBuys = pendingBuys.value,
    )
  }

  /**
   * 整份換掉。備份裡沒帶 token（匯出時選了不含）就保留這台現有的，不然匯入一次 token 就沒了；Firebase 欄位空白也保留這台的。
   * 來源是 SYNC 時，Firebase 的帳號設定與同步開關一律留這台的：雲端那份不能把同步關掉或換到別的帳號。
   * [contentUpdatedAt]：同步套用雲端那份時傳雲端的時間，兩邊才會一致；匯入用現在。
   */
  fun applyBackup(payload: BackupPayload, origin: ChangeOrigin, contentUpdatedAt: Instant = clock()) {
    val changed: Boolean
    synchronized(lock) {
      val cur = settings.value
      val incoming = payload.settings
      val fromSync = origin == ChangeOrigin.SYNC
      val settings = incoming.copy(
        finlabToken = incoming.finlabToken.ifBlank { cur.finlabToken },
        fugleApiKey = incoming.fugleApiKey.ifBlank { cur.fugleApiKey },
        firebaseProjectId = if (fromSync) cur.firebaseProjectId else incoming.firebaseProjectId.ifBlank { cur.firebaseProjectId },
        firebaseApiKey = if (fromSync) cur.firebaseApiKey else incoming.firebaseApiKey.ifBlank { cur.firebaseApiKey },
        firebaseEmail = if (fromSync) cur.firebaseEmail else incoming.firebaseEmail.ifBlank { cur.firebaseEmail },
        firebaseSync = if (fromSync) cur.firebaseSync else incoming.firebaseSync,
      )
      changed = listOf(
        _settings.set(settings),
        _rules.set(payload.rules),
        _sim.set(payload.sim),
        _opening.set(payload.opening),
        _trades.set(payload.trades),
        _cashMoves.set(payload.cashMoves),
        _pendingBuys.set(payload.pendingBuys),
      ).any { it }
      val stamp = contentUpdatedAt.truncatedTo(ChronoUnit.MILLIS)
      val stampChanged = _contentUpdatedAt.value != stamp
      _contentUpdatedAt.value = stamp
      if (changed && origin != ChangeOrigin.SYNC) markDirty()
      if (changed || stampChanged) persist()
    }
    if (changed) listeners.forEach { it(origin) }
  }

  fun refreshToken(): String = synchronized(lock) { secretValues.refreshToken }

  /**
   * 登入或換 token 後記下 session。[email] 同時寫進設定的 firebaseEmail（只顯示用），但不推進內容改動時間也不通知監聽者：
   * 登入本身不是內容改動，否則一台空白的新手機登入後會比雲端「新」，把雲端的資料蓋掉。
   */
  fun setSession(email: String, uid: String, refreshToken: String) {
    synchronized(lock) {
      secretValues = secretValues.copy(refreshToken = refreshToken)
      writeSecrets()
      _signedIn.value = refreshToken.isNotEmpty()
      _sync.value = _sync.value.copy(email = email, uid = uid)
      _settings.value = _settings.value.copy(firebaseEmail = email)
      persist()
    }
  }

  /** 登出，或 refresh token 失效：token、uid、email 一起清掉。 */
  fun clearSession() {
    synchronized(lock) {
      secretValues = secretValues.copy(refreshToken = "")
      writeSecrets()
      _signedIn.value = false
      _sync.value = _sync.value.copy(email = "", uid = "")
      _settings.value = _settings.value.copy(firebaseEmail = "")
      persist()
    }
  }

  /**
   * 一輪同步把這台跟雲端對齊後呼叫：記下雲端文件的 [base]（updateTime）。[changeCountAtStart] 是這一輪開始時的 [changeCount]，
   * 期間使用者又改過就維持 dirty，下一輪會再上傳。[moved] 是這一輪有資料搬動時的方向，沒搬就只更新 base。
   */
  fun markSynced(uid: String, base: String, changeCountAtStart: Long, moved: SyncDirection?, at: Instant = clock()) {
    synchronized(lock) {
      val s = _sync.value
      _sync.value = s.copy(
        syncBase = base,
        baseUid = uid,
        dirty = changeSeq.get() != changeCountAtStart,
        lastSyncAt = if (moved != null) at.toString() else s.lastSyncAt,
        lastDirection = moved ?: s.lastDirection,
      )
      persist()
    }
  }

  private fun markDirty() {
    changeSeq.incrementAndGet()
    _sync.value = _sync.value.copy(dirty = true)
  }

  /** 套用 [incoming] 時，這台有、它沒有的金鑰會被留下來（見 [applyBackup]）。 */
  fun keepsLocalSecrets(incoming: BackupPayload): Boolean {
    val s = settings.value
    return (incoming.settings.finlabToken.isBlank() && s.finlabToken.isNotBlank()) ||
      (incoming.settings.fugleApiKey.isBlank() && s.fugleApiKey.isNotBlank())
  }

  /** 留下的金鑰雲端還沒有：標成要上傳（不算使用者改內容，不改 contentUpdatedAt）。 */
  fun markSecretsUnsynced() {
    synchronized(lock) {
      markDirty()
      persist()
    }
  }

  fun markUpdateChecked(at: Instant = clock()) {
    synchronized(lock) {
      _updateCheckedAt.value = at
      persist()
    }
  }

  private fun mutate(block: (Snapshot) -> Unit) {
    val before: Snapshot
    val changed: Boolean
    synchronized(lock) {
      before = snapshot()
      block(before)
      changed = snapshot() != before
      if (changed) {
        _contentUpdatedAt.value = now()
        markDirty()
        persist()
      }
    }
    if (changed) listeners.forEach { it(ChangeOrigin.LOCAL) }
  }

  private data class Snapshot(
    val settings: AppSettings,
    val rules: Rules,
    val sim: SimSetup,
    val opening: Opening,
    val trades: List<Trade>,
    val cashMoves: List<CashMove>,
    val pendingBuys: List<PendingBuy>,
  )

  private fun snapshot() = Snapshot(settings.value, rules.value, sim.value, opening.value, trades.value, cashMoves.value, pendingBuys.value)

  private fun now(): Instant = clock().truncatedTo(ChronoUnit.MILLIS)

  private fun persist() {
    val file = StoreFile(
      settings = settings.value,
      rules = rules.value,
      sim = sim.value,
      opening = opening.value,
      trades = trades.value,
      cashMoves = cashMoves.value,
      pendingBuys = pendingBuys.value,
      contentUpdatedAt = _contentUpdatedAt.value.toString(),
      sync = _sync.value,
      updateCheckedAt = _updateCheckedAt.value?.toString() ?: "",
    )
    atomicWrite(stateFile, JSON.encodeToString(StoreFile.serializer(), file).toByteArray(Charsets.UTF_8))
  }

  private class ReadSecrets(val secrets: Secrets, val hadUnknownKeys: Boolean)

  private fun readSecrets(): ReadSecrets {
    if (!secretFile.isFile) return ReadSecrets(Secrets(), false)
    // 換機還原或 Keystore 金鑰被清掉時打不開：當成沒有，請使用者重新登入。
    return runCatching {
      val obj = JSON.parseToJsonElement(secrets.open(secretFile.readBytes()).toString(Charsets.UTF_8)).jsonObject
      if (obj.keys.any { it !in Secrets.serializer().descriptor.elementNames }) {
        ReadSecrets(Secrets(), true)
      } else {
        ReadSecrets(JSON.decodeFromJsonElement(Secrets.serializer(), obj), false)
      }
    }.getOrDefault(ReadSecrets(Secrets(), false))
  }

  private fun writeSecrets() {
    val plain = JSON.encodeToString(Secrets.serializer(), secretValues).toByteArray(Charsets.UTF_8)
    atomicWrite(secretFile, secrets.seal(plain))
  }

  internal companion object {
    val JSON = Json {
      ignoreUnknownKeys = true
      coerceInputValues = true
      encodeDefaults = true
    }

    fun atomicWrite(target: File, bytes: ByteArray) {
      val tmp = File(target.parentFile, target.name + ".tmp")
      tmp.writeBytes(bytes)
      try {
        Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
      } catch (e: AtomicMoveNotSupportedException) {
        Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
      } catch (e: IOException) {
        tmp.delete()
        throw e
      }
    }
  }
}

private fun <T> MutableStateFlow<T>.set(v: T): Boolean {
  if (value == v) return false
  value = v
  return true
}

private fun String.toInstantOrNull(): Instant? = if (isBlank()) null else runCatching { Instant.parse(this) }.getOrNull()

@Serializable
internal data class StoreFile(
  val settings: AppSettings = AppSettings(),
  val rules: Rules = Rules(),
  val sim: SimSetup = SimSetup(),
  val opening: Opening = Opening(),
  val trades: List<Trade> = emptyList(),
  val cashMoves: List<CashMove> = emptyList(),
  val pendingBuys: List<PendingBuy> = emptyList(),
  val contentUpdatedAt: String = "",
  val sync: SyncState = SyncState(),
  val updateCheckedAt: String = "",
)

@Serializable
internal data class Secrets(val refreshToken: String = "")
