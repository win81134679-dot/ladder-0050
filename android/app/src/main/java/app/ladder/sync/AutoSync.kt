package app.ladder.sync

import app.ladder.store.ChangeOrigin
import app.ladder.store.Store
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.launch

/**
 * 開了 Firebase 同步時：本機改動（不含套用雲端那份）停 [delayMs] 後跑一次 [FirebaseSync.syncNow]。
 * 雲端比這台新就不蓋過去，把衝突放在 [pendingConflict] 等畫面問。失敗留在 [FirebaseSync.status]，下次改動再試。
 */
class AutoSync(
  private val store: Store,
  private val sync: FirebaseSync,
  private val scope: CoroutineScope,
  private val delayMs: Long = 5_000,
) {
  private val kicks = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
  private val _pendingConflict = MutableStateFlow<SyncOutcome.Conflict?>(null)
  val pendingConflict: StateFlow<SyncOutcome.Conflict?> = _pendingConflict.asStateFlow()

  @OptIn(FlowPreview::class)
  fun start(): Job {
    val remove = store.addOnChanged { origin -> if (origin != ChangeOrigin.SYNC) kicks.tryEmit(Unit) }
    val job = scope.launch { kicks.debounce(delayMs).collect { runOnce() } }
    job.invokeOnCompletion { remove() }
    return job
  }

  /** App 啟動時呼叫一次（在背景執行緒）。 */
  fun onStartup() {
    if (!enabled()) return
    runCatching { sync.startupSync() }
  }

  fun clearConflict() {
    _pendingConflict.value = null
  }

  private fun runOnce() {
    if (!enabled()) return
    val out = runCatching { sync.syncNow() }.getOrNull()
    if (out is SyncOutcome.Conflict) _pendingConflict.value = out
  }

  private fun enabled(): Boolean = store.settings.value.firebaseSync && sync.isConfigured()
}
