package app.ladder.sync

import android.content.Context
import app.ladder.store.ChangeOrigin
import app.ladder.store.Store
import java.time.Duration
import java.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 多裝置自動同步的觸發時機（規格在 docs/同步與更新.md〈多裝置自動同步〉）：登入成功後、回到前景（距上次檢查滿 [resumeGapMs]）、
 * 前景時每 [intervalMs]、這台內容改動（不含套用雲端那份）停 [delayMs] 後。每次都是 [FirebaseSync.syncNow] 一輪。
 * 失敗不跳視窗，留在 [FirebaseSync.status]；兩邊都改過放在 [pendingConflict]，等使用者在設定頁按「選一份」。
 */
class AutoSync(
  private val store: Store,
  private val sync: FirebaseSync,
  private val scope: CoroutineScope,
  private val delayMs: Long = 5_000,
  private val intervalMs: Long = 300_000,
  private val resumeGapMs: Long = 60_000,
  private val clock: () -> Instant = Instant::now,
) {
  private val kicks = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
  private val _pendingConflict = MutableStateFlow<SyncOutcome.Conflict?>(null)
  val pendingConflict: StateFlow<SyncOutcome.Conflict?> = _pendingConflict.asStateFlow()

  @Volatile private var foreground = false
  @Volatile private var lastCheck: Instant? = null

  @OptIn(FlowPreview::class)
  fun start(): Job {
    val remove = store.addOnChanged { origin -> if (origin != ChangeOrigin.SYNC) kicks.tryEmit(Unit) }
    val job = scope.launch {
      launch { kicks.debounce(delayMs).collect { runRound(force = false) } }
      launch {
        while (isActive) {
          delay(intervalMs)
          if (foreground) runRound(force = false)
        }
      }
    }
    job.invokeOnCompletion { remove() }
    return job
  }

  /** Activity 的 onResume（在背景執行緒呼叫）：距上次檢查不到 [resumeGapMs] 就不打擾雲端。 */
  fun onForeground() {
    foreground = true
    val last = lastCheck
    if (last == null || Duration.between(last, clock()).toMillis() >= resumeGapMs) runRound(force = false)
  }

  fun onBackground() {
    foreground = false
  }

  /** 登入成功後：打開同步開關，馬上跑第一輪。 */
  suspend fun signIn(context: Context) {
    sync.signInWithGoogle(context)
    store.updateSettings { it.copy(firebaseSync = true) }
    withContext(Dispatchers.IO) { runRound(force = false) }
  }

  /** 設定頁「立即同步」：不看同步開關；沒登入就什麼都不做。 */
  fun syncNow(): SyncOutcome? = runRound(force = true)

  /** 背景工作用：要先同步，別台記的成交才會算進到價通知。同步沒開或沒登入就什麼都不做。 */
  fun syncIfEnabled(): SyncOutcome? = runRound(force = false)

  /** 使用者在比對對話框選了一份。失敗時衝突還在，狀態列會顯示原因。 */
  fun resolve(conflict: SyncOutcome.Conflict, keepRemote: Boolean) {
    val out = runCatching { sync.resolve(conflict, keepRemote) }.getOrNull() ?: return
    _pendingConflict.value = out as? SyncOutcome.Conflict
  }

  private fun runRound(force: Boolean): SyncOutcome? {
    if (!(force || store.settings.value.firebaseSync) || !sync.isConfigured()) return null
    lastCheck = clock()
    val out = runCatching { sync.syncNow() }.getOrNull() ?: return null
    _pendingConflict.value = out as? SyncOutcome.Conflict
    return out
  }
}
