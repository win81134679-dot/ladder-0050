package app.ladder.backup

import app.ladder.store.Store
import java.time.Instant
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

sealed interface BackupStatus {
  data object Idle : BackupStatus
  data class Written(val at: Instant, val location: String) : BackupStatus
  data class Failed(val at: Instant, val message: String) : BackupStatus
}

/**
 * Store 一有改動就排一次寫檔，[delayMs] 內再改就重新計時，所以連續拖滑桿只寫最後一次。
 * 內容（不計匯出時間）跟上次寫的一樣就不寫。[scope] 決定在哪個執行緒寫（App 用 IO）。
 */
class AutoBackup(
  private val store: Store,
  private val backup: BackupStore,
  private val scope: CoroutineScope,
  private val delayMs: Long = 2_000,
  private val clock: () -> Instant = Instant::now,
) {
  private val kicks = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
  private val _status = MutableStateFlow<BackupStatus>(BackupStatus.Idle)
  val status: StateFlow<BackupStatus> = _status.asStateFlow()
  private var lastWritten: String? = null

  @OptIn(FlowPreview::class)
  fun start(): Job {
    val remove = store.addOnChanged { kicks.tryEmit(Unit) }
    val job = scope.launch { kicks.debounce(delayMs).collect { writeIfChanged() } }
    job.invokeOnCompletion { remove() }
    return job
  }

  /** 回傳有沒有真的寫。設定裡關掉自動備份時不寫。 */
  @Synchronized
  fun writeIfChanged(): Boolean {
    if (!store.settings.value.autoBackup) return false
    val payload = store.toBackup(clock())
    val key = BackupCodec.encode(payload.copy(exportedAt = ""))
    if (key == lastWritten) return false
    return try {
      backup.write(payload)
      lastWritten = key
      _status.value = BackupStatus.Written(clock(), backup.describe())
      true
    } catch (e: Exception) {
      _status.value = BackupStatus.Failed(clock(), e.message ?: e::class.java.simpleName)
      false
    }
  }
}
