package app.ladder.watch

import android.content.Context
import android.net.Uri
import app.ladder.Bar
import app.ladder.quote.Quote
import app.ladder.watchlink.Decoded
import app.ladder.watchlink.WatchCodec
import app.ladder.watchlink.WatchSummary
import app.ladder.watchlink.sameContent
import com.google.android.gms.wearable.PutDataRequest
import com.google.android.gms.wearable.Wearable
import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await

/** 手機這邊用到的 Data Layer：讀寫自己發的那份 DataItem、問有沒有連著的手錶。測試換成假的。 */
interface WatchData {
  /** 這台手機自己在 [path] 寫過的那份；沒寫過回 null。 */
  suspend fun read(path: String): ByteArray?
  suspend fun write(path: String, bytes: ByteArray)
  suspend fun hasWatch(): Boolean
}

enum class PushOutcome { SENT, UNCHANGED, NO_DATA }

/**
 * 推給手錶的唯一入口。比的是 Data Layer 上現存的那份（行程重開也對得上），除了產生時間都一樣就不寫：
 * 每寫一次手錶就醒來重畫 Tile 與小格。前景輪詢、背景工作、每日更新可能同時推，用鎖排隊。
 */
class WatchPublisher(private val data: WatchData) {
  private val lock = Mutex()

  suspend fun publish(s: WatchSummary): PushOutcome = lock.withLock {
    val old = data.read(WatchCodec.PATH)?.let { (WatchCodec.decode(it) as? Decoded.Ok)?.summary }
    if (old != null && old.sameContent(s)) return@withLock PushOutcome.UNCHANGED
    data.write(WatchCodec.PATH, WatchCodec.encode(s))
    PushOutcome.SENT
  }
}

/**
 * Play 服務的 Data Layer。DataItem 是「最新狀態」：手錶離線時系統保留，連上自動送到；同一路徑每次整份取代。
 * 手機沒裝 Wear OS App 時 Play 服務丟 ApiException，呼叫端當成沒有手錶。
 */
class PlayWatchData(context: Context) : WatchData {
  private val app = context.applicationContext

  override suspend fun read(path: String): ByteArray? {
    val local = Wearable.getNodeClient(app).localNode.await().id
    val uri = Uri.Builder().scheme(PutDataRequest.WEAR_URI_SCHEME).authority(local).path(path).build()
    return Wearable.getDataClient(app).getDataItem(uri).await()?.data
  }

  override suspend fun write(path: String, bytes: ByteArray) {
    Wearable.getDataClient(app).putDataItem(PutDataRequest.create(path).setData(bytes).setUrgent()).await()
  }

  override suspend fun hasWatch(): Boolean = try {
    Wearable.getNodeClient(app).connectedNodes.await().isNotEmpty()
  } catch (e: CancellationException) {
    throw e
  } catch (e: Exception) {
    false
  }
}

/**
 * 決定「推哪一份」：行情讀快取檔（每日更新的 worker 寫的那份），盤中價取前景輪詢與背景工作裡最新的一筆，
 * 不然背景推完之後，前景留下的舊價又會把手錶蓋回去。[summary] 由 LadderApp 用首頁同一個 plan() 組。
 */
class WatchSync(
  private val publisher: WatchPublisher,
  private val bars: () -> List<Bar>?,
  private val summary: (List<Bar>, Quote?, Instant) -> WatchSummary?,
  private val clock: () -> Instant = Instant::now,
) {
  private val _quote = MutableStateFlow<Quote?>(null)
  val quote: StateFlow<Quote?> = _quote.asStateFlow()

  fun offerQuote(q: Quote?) {
    if (q == null) return
    _quote.update { old -> if (old == null || !q.at.isBefore(old.at)) q else old }
  }

  suspend fun push(): PushOutcome {
    val b = bars()?.takeIf { it.isNotEmpty() } ?: return PushOutcome.NO_DATA
    val s = summary(b, _quote.value, clock()) ?: return PushOutcome.NO_DATA
    return publisher.publish(s)
  }
}
